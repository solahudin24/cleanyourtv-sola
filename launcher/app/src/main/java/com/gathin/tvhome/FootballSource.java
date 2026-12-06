package com.gathin.tvhome;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The football card's fixtures: from the sola-bola cache (football_cache_url), with TheSportsDB as backup when
 * the cache cannot be reached. The result is a small JSON ({"events": [...]}, TheSportsDB-style field names)
 * that HomeWidgets caches and draws. Everything here runs off the UI thread.
 */
final class FootballSource {

    static final String MAIN = "utama";

    static final String PREF_TEAM_ID = "football_fm_id";
    static final String PREF_TEAM_NAME = "football_fm_name";
    static final String PREF_TEAM_LEAGUE = "football_fm_league";
    static final String PREF_ERROR = "football_error";

    private FootballSource() {
    }

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(Config.SETTINGS_NAME, Context.MODE_PRIVATE);
    }

    /** Part of the fixtures' cache key. */
    static String source(Context c) {
        return MAIN;
    }

    static String teamId(Context c) {
        String id = prefs(c).getString(PREF_TEAM_ID, "");
        return id.isEmpty() ? c.getString(R.string.football_team_id).trim() : id;
    }

    static String teamName(Context c) {
        String name = prefs(c).getString(PREF_TEAM_NAME, "");
        return name.isEmpty() ? c.getString(R.string.football_team_name).trim() : name;
    }

    /** The team's badge, served by the cache; "" without one. */
    static String badge(Context c, String teamId) {
        String cache = cacheUrl(c);
        return cache.isEmpty() || teamId == null || !teamId.matches("\\d+") ? "" : cache + "/logo/" + teamId + ".png";
    }

    /** Set when the last fixtures came from the backup source, for the settings screen. */
    static final String PREF_BACKUP = "football_backup";
    private static final String PREF_TSDB_IDS = "football_tsdb_ids";
    private static final String TSDB = "https://www.thesportsdb.com/api/v1/json/123/";

    /**
     * The team's fixtures from the cache; if it cannot be reached, from TheSportsDB (last and next matches, no
     * table or form). Throws, with a message fit for the settings screen, when neither works.
     */
    static String fetch(Context c, String teamId, String teamName) throws Exception {
        String cache = cacheUrl(c);
        if (!cache.isEmpty()) {
            try {
                String body = get(cache + "/tim/" + teamId + "?nama=" + URLEncoder.encode(teamName, "UTF-8"), 1 << 20);
                JSONObject o = new JSONObject(body);
                if (o.optJSONArray("events") == null) throw new java.io.IOException("no events");
                prefs(c).edit().putBoolean(PREF_BACKUP, "thesportsdb".equals(o.optString("source"))).apply();
                return body;
            } catch (Exception cacheFailed) {
                // the cache is down: TheSportsDB below
            }
        }
        try {
            String out = sportsDb(c, teamId, teamName);
            prefs(c).edit().putBoolean(PREF_BACKUP, true).apply();
            return out;
        } catch (Exception backupFailed) {
            throw new Exception("Jadwal tidak bisa diambil");
        }
    }

    // ---- TheSportsDB, the backup ------------------------------------------------------------------

    /**
     * The backup: TheSportsDB's free key. Its "next" and "last" give one match each, with the competition and
     * round; whole rounds around those (eventsround) give the team's other matches. A competition it does
     * not cover (the ASEAN Club Championship) is simply missing.
     */
    private static String sportsDb(Context c, String teamId, String teamName) throws Exception {
        String id = sportsDbId(c, teamId, teamName);
        JSONArray next = new JSONObject(get(TSDB + "eventsnext.php?id=" + id, 1 << 20)).optJSONArray("events");
        Thread.sleep(2100);
        JSONArray last = new JSONObject(get(TSDB + "eventslast.php?id=" + id, 1 << 20)).optJSONArray("results");
        // the rounds to read: the next match's and the two after it, the last match's and the two after it
        java.util.LinkedHashSet<String> rounds = new java.util.LinkedHashSet<>();
        for (JSONArray list : new JSONArray[]{next, last}) {
            for (int i = 0; list != null && i < list.length(); i++) {
                JSONObject e = list.getJSONObject(i);
                String league = e.optString("idLeague");
                String season = e.optString("strSeason");
                int round = e.optInt("intRound", -1);
                if (!league.matches("\\d+") || round < 0 || season.isEmpty()) continue;
                for (int r = round; r <= round + 2; r++) rounds.add(league + "|" + r + "|" + season);
            }
        }
        java.util.LinkedHashMap<String, JSONObject> byId = new java.util.LinkedHashMap<>();
        for (JSONArray list : new JSONArray[]{last, next}) {
            for (int i = 0; list != null && i < list.length(); i++) byId.put(list.getJSONObject(i).optString("idEvent"), list.getJSONObject(i));
        }
        for (String key : rounds) {
            String[] k = key.split("\\|");
            Thread.sleep(2100);   // the free key allows about 30 requests a minute
            try {
                JSONArray events = new JSONObject(get(TSDB + "eventsround.php?id=" + k[0] + "&r=" + k[1] + "&s="
                        + URLEncoder.encode(k[2], "UTF-8"), 1 << 20)).optJSONArray("events");
                for (int i = 0; events != null && i < events.length(); i++) {
                    JSONObject e = events.getJSONObject(i);
                    if (id.equals(e.optString("idHomeTeam")) || id.equals(e.optString("idAwayTeam"))) {
                        byId.put(e.optString("idEvent"), e);
                    }
                }
            } catch (Exception ignored) {
                // one round missing still leaves the rest
            }
        }
        Instant now = Instant.now();
        List<JSONObject> played = new ArrayList<>();
        List<JSONObject> ahead = new ArrayList<>();
        for (JSONObject e : byId.values()) {
            Instant start = tsdbStart(e);
            if (start == null) continue;
            String state = e.optString("strStatus");
            if ("Postponed".equalsIgnoreCase(state) || "Cancelled".equalsIgnoreCase(state)) continue;
            boolean finished = state.equals("FT") || state.equals("AET") || state.equals("PEN")
                    || state.equalsIgnoreCase("Match Finished");
            boolean started = finished || (!state.isEmpty() && !state.equals("NS") && !state.equalsIgnoreCase("Not Started"));
            boolean home = id.equals(e.optString("idHomeTeam"));
            JSONObject o = new JSONObject();
            o.put("idEvent", "tsdb-" + e.optString("idEvent"));
            o.put("strTimestamp", start.toString());
            o.put("idHomeTeam", home ? teamId : "tsdb-" + e.optString("idHomeTeam"));
            o.put("idAwayTeam", home ? "tsdb-" + e.optString("idAwayTeam") : teamId);
            o.put("strHomeTeam", e.optString("strHomeTeam"));
            o.put("strAwayTeam", e.optString("strAwayTeam"));
            o.put("strHomeTeamBadge", home ? badge(c, teamId) : HomeWidgets.clean(e.optString("strHomeTeamBadge")));
            o.put("strAwayTeamBadge", home ? HomeWidgets.clean(e.optString("strAwayTeamBadge")) : badge(c, teamId));
            o.put("strLeague", e.optString("strLeague"));
            o.put("fmStatus", true);
            o.put("fmStarted", started);
            o.put("fmFinished", finished);
            o.put("liveText", "");
            String hs = HomeWidgets.clean(e.optString("intHomeScore"));
            String as = HomeWidgets.clean(e.optString("intAwayScore"));
            if (finished && !hs.isEmpty() && !as.isEmpty()) {
                o.put("intHomeScore", hs);
                o.put("intAwayScore", as);
            }
            if (finished) played.add(o);
            else if (start.plus(Duration.ofHours(5)).isAfter(now)) ahead.add(o);
        }
        java.util.Comparator<JSONObject> byStart = (a, b) -> a.optString("strTimestamp").compareTo(b.optString("strTimestamp"));
        Collections.sort(played, byStart);
        Collections.sort(ahead, byStart);
        if (played.isEmpty() && ahead.isEmpty()) throw new java.io.IOException("no matches");
        List<JSONObject> out = new ArrayList<>();
        JSONObject summary = new JSONObject();
        if (!played.isEmpty()) {
            JSONObject l = played.get(played.size() - 1);
            out.add(l);
            boolean home = teamId.equals(l.optString("idHomeTeam"));
            int hs = l.optInt("intHomeScore", -1), as = l.optInt("intAwayScore", -1);
            if (hs >= 0 && as >= 0) {
                int ours = home ? hs : as, theirs = home ? as : hs;
                summary.put("lastResult", ours > theirs ? "W" : ours < theirs ? "L" : "D");
                summary.put("lastScore", ours + "-" + theirs);
                summary.put("lastOpponent", home ? l.optString("strAwayTeam") : l.optString("strHomeTeam"));
                summary.put("lastStartMs", Instant.parse(l.optString("strTimestamp")).toEpochMilli());
            }
        }
        for (int i = 0; i < ahead.size() && i < 3; i++) out.add(ahead.get(i));
        return wrap(out, summary);
    }

    /** TheSportsDB's kick-off, in UTC. */
    private static Instant tsdbStart(JSONObject e) {
        try {
            String ts = HomeWidgets.clean(e.optString("strTimestamp"));
            if (!ts.isEmpty()) {
                if (ts.endsWith("Z")) return Instant.parse(ts);
                if (ts.contains("+")) return java.time.OffsetDateTime.parse(ts).toInstant();
                return LocalDateTime.parse(ts).toInstant(java.time.ZoneOffset.UTC);
            }
            String date = HomeWidgets.clean(e.optString("dateEvent"));
            String time = HomeWidgets.clean(e.optString("strTime"));
            if (date.isEmpty() || time.isEmpty()) return null;
            return LocalDateTime.parse(date + "T" + (time.length() > 8 ? time.substring(0, 8) : time))
                    .toInstant(java.time.ZoneOffset.UTC);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /** The team's TheSportsDB id, found by name once and remembered per team id. */
    private static String sportsDbId(Context c, String teamId, String teamName) throws Exception {
        SharedPreferences p = prefs(c);
        JSONObject ids = new JSONObject(p.getString(PREF_TSDB_IDS, "{}"));
        String known = ids.optString(teamId);
        if (known.matches("\\d+")) return known;
        String found = "";
        for (String term : new String[]{teamName, teamName.replaceAll("(?i)\\b(FC|F\\.C\\.|SC|CF)\\b", "").trim()}) {
            JSONArray teams = new JSONObject(get(TSDB + "searchteams.php?t="
                    + URLEncoder.encode(term.replace(' ', '_'), "UTF-8"), 1 << 20)).optJSONArray("teams");
            for (int i = 0; teams != null && i < teams.length(); i++) {
                JSONObject t = teams.getJSONObject(i);
                if ("Soccer".equalsIgnoreCase(t.optString("strSport")) && t.optString("idTeam").matches("\\d+")) {
                    found = t.optString("idTeam");
                    break;
                }
            }
            if (!found.isEmpty()) break;
            Thread.sleep(2100);
        }
        if (found.isEmpty()) throw new java.io.IOException("team not on TheSportsDB");
        ids.put(teamId, found);
        p.edit().putString(PREF_TSDB_IDS, ids.toString()).apply();
        return found;
    }

    /** About a match's length with half time and stoppage; the result is asked for no sooner. */
    static final Duration EXPECTED_LENGTH = Duration.ofMinutes(115);

    /** The sola-bola cache's address from config.xml, or "" when none is set. */
    static String cacheUrl(Context c) {
        String url = c.getString(R.string.football_cache_url).trim();
        while (url.endsWith("/")) url = url.substring(0, url.length() - 1);
        return url.startsWith("https://") ? url : "";
    }

    /** Teams whose name matches {@code term}, from the cache: {id, name, league} each. */
    static List<String[]> searchTeams(Context c, String term) throws Exception {
        String cache = cacheUrl(c);
        if (cache.isEmpty()) throw new java.io.IOException("no cache");
        JSONArray found = new JSONArray(get(cache + "/cari?q=" + URLEncoder.encode(term, "UTF-8").replace("+", "%20"), 1 << 20));
        List<String[]> out = new ArrayList<>();
        for (int i = 0; i < found.length(); i++) {
            JSONObject t = found.getJSONObject(i);
            if (t.optString("id").matches("\\d+")) out.add(new String[]{t.optString("id"), t.optString("name"), t.optString("league")});
        }
        return out;
    }

    // ---- helpers ----------------------------------------------------------------------------------

    private static String wrap(List<JSONObject> events) throws Exception {
        return wrap(events, null);
    }

    private static String wrap(List<JSONObject> events, JSONObject team) throws Exception {
        JSONArray a = new JSONArray();
        for (JSONObject e : events) a.put(e);
        JSONObject o = new JSONObject().put("events", a);
        if (team != null && team.length() > 0) o.put("team", team);
        return o.toString();
    }

    static String plain(String s) {
        return java.text.Normalizer.normalize(s == null ? "" : s, java.text.Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }

    static final class HttpError extends Exception {
        final int code;

        HttpError(int code) {
            super("HTTP " + code);
            this.code = code;
        }
    }

    private static String get(String url, int limit) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10_000);
        c.setReadTimeout(30_000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 12) cleanyourtv-home-widgets");
        c.setRequestProperty("Accept", "text/html,application/json");
        return read(c, limit);
    }

    private static String read(HttpURLConnection c, int limit) throws Exception {
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new HttpError(code);
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                byte[] b = new byte[16384];
                int n;
                while ((n = in.read(b)) > 0) {
                    buf.write(b, 0, n);
                    if (buf.size() > limit) throw new java.io.IOException("reply too large");
                }
                return new String(buf.toByteArray(), StandardCharsets.UTF_8);
            }
        } finally {
            c.disconnect();
        }
    }
}
