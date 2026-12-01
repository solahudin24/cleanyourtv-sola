package com.gathin.tvhome;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/**
 * Launcher settings: type a postal code, pick the village (desa/kelurahan) from the list, and its
 * coordinates become the prayer-time location. The lookup fetches one small text file for that postal
 * code (a few hundred bytes) once; the times themselves are computed on the TV.
 */
final class PrayerLocationPicker {

    private PrayerLocationPicker() {
    }

    /** The saved place's name, for the settings row. */
    static String currentName(Context context) {
        return context.getSharedPreferences(Config.SETTINGS_NAME, Context.MODE_PRIVATE)
                .getString(HomeWidgets.PREF_NAME, HomeWidgets.DEFAULT_NAME);
    }

    static void show(Activity activity, Runnable onChanged) {
        EditText input = new EditText(activity);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setHint("Contoh: 40294");
        input.setSingleLine(true);
        FrameLayout box = new FrameLayout(activity);
        int pad = (int) (24 * activity.getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(input);
        new AlertDialog.Builder(activity)
                .setTitle("Lokasi jadwal sholat")
                .setMessage("Masukkan kode pos, lalu pilih desa atau kelurahan.")
                .setView(box)
                .setPositiveButton("Cari", (d, w) -> search(activity, input.getText().toString().trim(), onChanged))
                .setNeutralButton("Pakai Kota Bandung", (d, w) -> {
                    save(activity, HomeWidgets.DEFAULT_NAME, HomeWidgets.DEFAULT_LAT, HomeWidgets.DEFAULT_LON,
                            HomeWidgets.DEFAULT_ELEV);
                    onChanged.run();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
        input.requestFocus();
    }

    /**
     * One tab-separated file per postal code, from github.com/solahudin24/kodepos-data (built from
     * sooluh/kodepos, Apache-2.0). The CDN comes first; GitHub itself is the fallback.
     */
    private static final String[] SOURCES = {
            "https://cdn.jsdelivr.net/gh/solahudin24/kodepos-data@1/%s.tsv",
            "https://raw.githubusercontent.com/solahudin24/kodepos-data/v1.0.0/%s.tsv",
    };

    /** A line is: village, district, regency, latitude, longitude, elevation (tab-separated). */
    static List<Place> parse(String text) {
        List<Place> places = new ArrayList<>();
        for (String line : text.split("\n")) {
            String[] f = line.split("\t");
            if (f.length < 5) continue;
            try {
                String village = f[0].trim();
                String regency = f[2].trim();
                String label = village + ", " + f[1].trim() + ", " + regency;
                String place = regency.isEmpty() ? village : village + ", " + regency;
                double elev = f.length > 5 ? Double.parseDouble(f[5].trim()) : 0;
                places.add(new Place(label, place, Double.parseDouble(f[3].trim()),
                        Double.parseDouble(f[4].trim()), elev));
            } catch (NumberFormatException ignored) {
                // a damaged line is skipped
            }
            if (places.size() >= 60) break;
        }
        return places;
    }

    /** The places for a postal code; empty if it is not in the data; throws if no source can be reached. */
    private static List<Place> lookup(String code) throws Exception {
        Exception failure = null;
        boolean reached = false;
        for (String source : SOURCES) {
            try {
                List<Place> places = parse(HomeWidgets.get(String.format(source, code)));
                if (!places.isEmpty()) return places;
                reached = true;
            } catch (Exception e) {
                if (e.getMessage() != null && e.getMessage().startsWith("HTTP 404")) {
                    reached = true;   // the source answered: it has no such postal code
                } else {
                    failure = e;
                }
            }
        }
        if (!reached && failure != null) throw failure;
        return new ArrayList<>();
    }

    static final class Place {
        final String label;
        final String place;
        final double lat, lon, elev;

        Place(String label, String place, double lat, double lon, double elev) {
            this.label = label;
            this.place = place;
            this.lat = lat;
            this.lon = lon;
            this.elev = elev;
        }
    }

    private static void search(Activity activity, String code, Runnable onChanged) {
        if (!code.matches("\\d{5}")) {
            Toast.makeText(activity, "Kode pos harus 5 angka", Toast.LENGTH_SHORT).show();
            return;
        }
        Toast.makeText(activity, "Mencari " + code + "…", Toast.LENGTH_SHORT).show();
        Handler main = new Handler(Looper.getMainLooper());
        Thread t = new Thread(() -> {
            List<Place> places = new ArrayList<>();
            String error = null;
            try {
                places.addAll(lookup(code));
            } catch (Exception e) {
                error = "Gagal mengambil data. Cek koneksi internet.";
            }
            final String message = error;
            main.post(() -> {
                if (activity.isFinishing()) return;
                if (message != null) {
                    Toast.makeText(activity, message, Toast.LENGTH_LONG).show();
                } else if (places.isEmpty()) {
                    Toast.makeText(activity, "Kode pos " + code + " tidak ditemukan", Toast.LENGTH_LONG).show();
                } else {
                    choose(activity, code, places, onChanged);
                }
            });
        }, "kodepos");
        t.setDaemon(true);
        t.start();
    }

    private static void choose(Activity activity, String code, List<Place> places, Runnable onChanged) {
        String[] labels = new String[places.size()];
        for (int i = 0; i < labels.length; i++) labels[i] = places.get(i).label;
        new AlertDialog.Builder(activity)
                .setTitle("Pilih desa/kelurahan (" + code + ")")
                .setItems(labels, (d, which) -> {
                    Place p = places.get(which);
                    save(activity, p.place, p.lat, p.lon, Double.isNaN(p.elev) ? 0 : p.elev);
                    Toast.makeText(activity, "Lokasi sholat: " + p.place, Toast.LENGTH_SHORT).show();
                    onChanged.run();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private static void save(Context context, String name, double lat, double lon, double elev) {
        SharedPreferences prefs = context.getSharedPreferences(Config.SETTINGS_NAME, Context.MODE_PRIVATE);
        prefs.edit()
                .putString(HomeWidgets.PREF_NAME, name)
                .putLong(HomeWidgets.PREF_LAT, Double.doubleToLongBits(lat))
                .putLong(HomeWidgets.PREF_LON, Double.doubleToLongBits(lon))
                .putLong(HomeWidgets.PREF_ELEV, Double.doubleToLongBits(elev))
                .apply();
        Adzan.schedule(context);
    }
}
