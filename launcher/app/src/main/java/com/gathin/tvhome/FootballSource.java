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
 * The football card's fixtures, from FotMob. FotMob's data API now wants a signed header (x-mas) for the team
 * and match endpoints, so the same JSON is read from the public web pages instead: each page carries it in
 * its __NEXT_DATA__ script, in the same shape the API returned. Team search still uses the open suggest API.
 * The result is a small JSON ({"events": [...]}, TheSportsDB-style field names) that HomeWidgets caches and
 * draws. Everything here runs off the UI thread.
 */
final class FootballSource {

    static final String FOTMOB = "fotmob";

    static final String PREF_TEAM_ID = "football_fm_id";
    static final String PREF_TEAM_NAME = "football_fm_name";
    static final String PREF_TEAM_LEAGUE = "football_fm_league";
    static final String PREF_ERROR = "football_error";
    private static final String FOTMOB_API = "https://www.fotmob.com/api/data/";
    private static final String FOTMOB_WEB = "https://www.fotmob.com/";

    private FootballSource() {
    }

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(Config.SETTINGS_NAME, Context.MODE_PRIVATE);
    }

    /** The only source now; kept as a value so the cache key stays what it was. */
    static String source(Context c) {
        return FOTMOB;
    }

    static String teamId(Context c) {
        String id = prefs(c).getString(PREF_TEAM_ID, "");
        return id.isEmpty() ? c.getString(R.string.football_team_id).trim() : id;
    }

    static String teamName(Context c) {
        String name = prefs(c).getString(PREF_TEAM_NAME, "");
        return name.isEmpty() ? c.getString(R.string.football_team_name).trim() : name;
    }

    static String badge(String fotmobTeamId) {
        return fotmobTeamId == null || !fotmobTeamId.matches("\\d+") ? ""
                : "https://images.fotmob.com/image_resources/logo/teamlogo/" + fotmobTeamId + "_small.png";
    }

    /** Set when the last fixtures came from the backup source, for the settings screen. */
    static final String PREF_BACKUP = "football_backup";
    private static final String PREF_TSDB_IDS = "football_tsdb_ids";
    private static final String TSDB = "https://www.thesportsdb.com/api/v1/json/123/";

    /**
     * The team's fixtures from FotMob; if FotMob cannot be read, from TheSportsDB (last and next matches, no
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
                // the cache is down: the TV asks FotMob itself, as before
            }
        }
        try {
            String out = fotmob(teamId);
            prefs(c).edit().putBoolean(PREF_BACKUP, false).apply();
            return out;
        } catch (Exception fotmobFailed) {
            try {
                String out = sportsDb(c, teamId, teamName);
                prefs(c).edit().putBoolean(PREF_BACKUP, true).apply();
                return out;
            } catch (Exception ignored) {
                throw fotmobFailed;
            }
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
            o.put("strHomeTeamBadge", home ? badge(teamId) : HomeWidgets.clean(e.optString("strHomeTeamBadge")));
            o.put("strAwayTeamBadge", home ? HomeWidgets.clean(e.optString("strAwayTeamBadge")) : badge(teamId));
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

    /** The team's TheSportsDB id, found by name once and remembered per FotMob id. */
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

    /**
     * The JSON a FotMob page embeds (its __NEXT_DATA__ script), at props.pageProps. The page is served to any
     * browser, so it needs no signed header.
     */
    static JSONObject pageProps(String url, int limit) throws Exception {
        String html = get(url, limit);
        String marker = "id=\"__NEXT_DATA__\"";
        int at = html.indexOf(marker);
        int start = at < 0 ? -1 : html.indexOf('>', at);
        int end = start < 0 ? -1 : html.indexOf("</script>", start);
        if (end < 0) throw new java.io.IOException("no page data");
        JSONObject props = new JSONObject(html.substring(start + 1, end)).optJSONObject("props");
        JSONObject page = props == null ? null : props.optJSONObject("pageProps");
        if (page == null) throw new java.io.IOException("no page data");
        return page;
    }

    // ---- FotMob -----------------------------------------------------------------------------------

    private static String fotmob(String teamId) throws Exception {
        JSONObject team;
        try {
            // The fixtures tab redirects to the team's own slug; its data holds the same "team-<id>" object
            // the old teams API returned.
            JSONObject fallback = pageProps(FOTMOB_WEB + "teams/" + teamId + "/fixtures", 6 << 20).optJSONObject("fallback");
            team = fallback == null ? null : fallback.optJSONObject("team-" + teamId);
            if (team == null) throw new java.io.IOException("no team data");
        } catch (Exception e) {
            throw new Exception("FotMob tidak bisa dihubungi");
        }
        JSONObject fixtures = team.optJSONObject("fixtures");
        JSONObject all = fixtures == null ? null : fixtures.optJSONObject("allFixtures");
        JSONArray list = all == null ? null : all.optJSONArray("fixtures");
        if (list == null) throw new Exception("FotMob tidak memberi jadwal untuk tim ini");
        refreshLive(list);
        Instant since = Instant.now().minus(Duration.ofHours(36));
        List<JSONObject> out = new ArrayList<>();
        for (int i = 0; i < list.length(); i++) {
            JSONObject m = list.getJSONObject(i);
            JSONObject status = m.optJSONObject("status");
            JSONObject home = m.optJSONObject("home");
            JSONObject away = m.optJSONObject("away");
            if (status == null || home == null || away == null || status.optBoolean("cancelled")) continue;
            Instant start;
            try {
                start = Instant.parse(status.optString("utcTime"));
            } catch (RuntimeException e) {
                continue;
            }
            if (start.isBefore(since)) continue;
            JSONObject e = new JSONObject();
            e.put("idEvent", "fm-" + m.optString("id"));
            e.put("strTimestamp", start.toString());
            String homeId = home.optString("id");
            String awayId = away.optString("id");
            e.put("idHomeTeam", homeId.equals(teamId) ? teamId : "fm-" + homeId);
            e.put("idAwayTeam", awayId.equals(teamId) ? teamId : "fm-" + awayId);
            e.put("strHomeTeam", home.optString("name"));
            e.put("strAwayTeam", away.optString("name"));
            e.put("strHomeTeamBadge", badge(homeId));
            e.put("strAwayTeamBadge", badge(awayId));
            JSONObject tournament = m.optJSONObject("tournament");
            e.put("strLeague", tournament == null ? "" : tournament.optString("name"));
            // FotMob's own word on where the match stands: the card goes by this, not by a guessed length.
            e.put("fmStatus", true);
            e.put("fmStarted", status.optBoolean("started"));
            e.put("fmFinished", status.optBoolean("finished"));
            e.put("liveText", liveText(status));
            if (status.optBoolean("started")) {
                String[] score = status.optString("scoreStr").split("-");
                if (score.length == 2) {
                    e.put("intHomeScore", score[0].trim());
                    e.put("intAwayScore", score[1].trim());
                } else {
                    e.put("intHomeScore", home.optString("score"));
                    e.put("intAwayScore", away.optString("score"));
                }
            }
            out.add(e);
            if (out.size() >= 12) break;
        }
        JSONObject summary = teamSummary(team, teamId);
        applyLatestFinished(summary, list, teamId);
        return wrap(out, summary);
    }

    /**
     * The team page freezes a match's status at kick-off, so its final score shows late. No live score is
     * followed: only once a match should be over (EXPECTED_LENGTH after kick-off) and the team page still has
     * it unfinished is it read from its own match page, for the result. Whatever that page says replaces the
     * status in the fixture; if it cannot be read, the team page's status stays as it was.
     */
    /** About a match's length with half time and stoppage; the result is asked for no sooner. */
    static final Duration EXPECTED_LENGTH = Duration.ofMinutes(115);

    static void refreshLive(JSONArray fixtures) {
        Instant now = Instant.now();
        for (int i = 0; i < fixtures.length(); i++) {
            try {
                JSONObject m = fixtures.getJSONObject(i);
                JSONObject status = m.optJSONObject("status");
                if (status == null || status.optBoolean("finished") || status.optBoolean("cancelled")) continue;
                Instant start = Instant.parse(status.optString("utcTime"));
                // Between the expected end and 5 hours after kick-off (extra time, delays, a TV that was off).
                boolean shouldBeOver = !start.plus(EXPECTED_LENGTH).isAfter(now)
                        && start.isAfter(now.minus(Duration.ofHours(5)));
                if (!shouldBeOver) continue;
                String id = m.optString("id");
                if (!id.matches("\\d+")) continue;
                JSONObject details = pageProps(FOTMOB_WEB + "match/" + id, 6 << 20);
                JSONObject header = details.optJSONObject("header");
                JSONObject live = header == null ? null : header.optJSONObject("status");
                if (live == null) continue;
                for (String key : new String[]{"started", "finished", "cancelled", "ongoing", "scoreStr", "liveTime",
                        "halfs", "reason"}) {
                    if (live.has(key)) status.put(key, live.get(key));
                }
            } catch (Exception ignored) {
                // this match keeps the team page's status; the next poll tries again
            }
        }
    }

    /**
     * The minute FotMob shows for a match in play ("67'", "45+2'"), or "HT" at half time; "" when it gives
     * none. The field names are read loosely: whatever is missing just leaves the card saying LIVE.
     */
    static String liveText(JSONObject status) {
        JSONObject reason = status.optJSONObject("reason");
        String key = reason == null ? "" : reason.optString("shortKey");
        JSONObject live = status.optJSONObject("liveTime");
        // FotMob wraps the minute in invisible direction marks and a typographic apostrophe
        String shortText = live == null ? "" : live.optString("short").replace("\u200E", "").replace("\u200F", "")
                .replace('\u2019', '\'').trim();
        if (key.startsWith("halftime") || "HT".equalsIgnoreCase(shortText)) return "HT";
        // the match page marks the break by the first half having ended and the second not yet begun
        JSONObject halfs = status.optJSONObject("halfs");
        if (halfs != null && !status.optBoolean("finished") && !halfs.optString("firstHalfEnded").isEmpty()
                && halfs.optString("secondHalfStarted").isEmpty() && halfs.optString("firstExtraHalfStarted").isEmpty()) {
            return "HT";
        }
        return shortText;
    }

    /**
     * FotMob fills the team's form a little after the fixture list. If the newest finished fixture is
     * newer than the last form entry, the summary takes it from the fixture so "Terakhir" does not wait.
     */
    static void applyLatestFinished(JSONObject summary, JSONArray fixtures, String teamId) {
        try {
            JSONObject best = null;
            Instant bestStart = null;
            for (int i = 0; i < fixtures.length(); i++) {
                JSONObject m = fixtures.getJSONObject(i);
                JSONObject status = m.optJSONObject("status");
                if (status == null || !status.optBoolean("finished") || status.optBoolean("cancelled")) continue;
                Instant start;
                try {
                    start = Instant.parse(status.optString("utcTime"));
                } catch (RuntimeException e) {
                    continue;
                }
                if (bestStart == null || start.isAfter(bestStart)) {
                    best = m;
                    bestStart = start;
                }
            }
            if (best == null) return;
            String[] score = best.getJSONObject("status").optString("scoreStr").split("-");
            if (score.length != 2) return;
            JSONObject home = best.getJSONObject("home");
            JSONObject away = best.getJSONObject("away");
            boolean weHome = teamId.equals(home.optString("id"));
            if (!weHome && !teamId.equals(away.optString("id"))) return;
            int homeGoals = Integer.parseInt(score[0].trim());
            int awayGoals = Integer.parseInt(score[1].trim());
            int ours = weHome ? homeGoals : awayGoals;
            int theirs = weHome ? awayGoals : homeGoals;
            long formUntil = summary.optLong("lastStartMs", 0);
            if (formUntil >= bestStart.toEpochMilli()) return;   // the form already has this match
            String result = ours > theirs ? "W" : ours < theirs ? "L" : "D";
            JSONArray form = summary.optJSONArray("form");
            JSONArray next = new JSONArray();
            if (form != null) {
                for (int i = Math.max(0, form.length() - 4); i < form.length(); i++) next.put(form.get(i));
            }
            next.put(result);
            summary.put("form", next);
            summary.put("lastResult", result);
            summary.put("lastScore", ours + "-" + theirs);
            summary.put("lastOpponent", (weHome ? away : home).optString("name"));
            summary.put("lastStartMs", bestStart.toEpochMilli());
        } catch (Exception ignored) {
            // the form from FotMob's own summary stays as it was
        }
    }

    /**
     * For the full football card: the league position and points, and the last five results with the most
     * recent one spelled out. Whatever FotMob does not give is simply left out.
     */
    static JSONObject teamSummary(JSONObject team, String teamId) {
        JSONObject out = new JSONObject();
        try {
            JSONArray tables = team.optJSONArray("table");
            JSONObject data = tables == null || tables.length() == 0 ? null : tables.getJSONObject(0).optJSONObject("data");
            JSONObject table = data == null ? null : data.optJSONObject("table");
            JSONArray rows = table == null ? null : table.optJSONArray("all");
            for (int i = 0; rows != null && i < rows.length(); i++) {
                JSONObject r = rows.getJSONObject(i);
                if (teamId.equals(r.optString("id"))) {
                    out.put("rank", r.optInt("idx"));
                    out.put("points", r.optInt("pts"));
                    out.put("league", data.optString("leagueName"));
                    break;
                }
            }
            JSONObject overview = team.optJSONObject("overview");
            JSONArray form = overview == null ? null : overview.optJSONArray("teamForm");
            if (form != null && form.length() > 0) {
                JSONArray results = new JSONArray();
                for (int i = Math.max(0, form.length() - 5); i < form.length(); i++) {
                    results.put(form.getJSONObject(i).optString("resultString"));
                }
                out.put("form", results);
                JSONObject last = form.getJSONObject(form.length() - 1);
                JSONObject tip = last.optJSONObject("tooltipText");
                JSONObject home = last.optJSONObject("home");
                JSONObject away = last.optJSONObject("away");
                if (tip != null && home != null && away != null) {
                    boolean weHome = home.optBoolean("isOurTeam") || teamId.equals(home.optString("id"));
                    int ours = weHome ? tip.optInt("homeScore") : tip.optInt("awayScore");
                    int theirs = weHome ? tip.optInt("awayScore") : tip.optInt("homeScore");
                    try {
                        out.put("lastStartMs", Instant.parse(last.getJSONObject("date").optString("utcTime")).toEpochMilli());
                    } catch (RuntimeException | org.json.JSONException ignored) {
                        // without the date the fixture list may replace "Terakhir" a little early; harmless
                    }
                    out.put("lastResult", last.optString("resultString"));
                    out.put("lastScore", ours + "-" + theirs);
                    out.put("lastOpponent", (weHome ? away : home).optString("name"));
                }
            }
        } catch (Exception ignored) {
            // a partial summary is still useful; the card hides what is missing
        }
        return out;
    }

    /** The sola-bola cache's address from config.xml, or "" when the TV reads FotMob itself. */
    static String cacheUrl(Context c) {
        String url = c.getString(R.string.football_cache_url).trim();
        while (url.endsWith("/")) url = url.substring(0, url.length() - 1);
        return url.startsWith("https://") ? url : "";
    }

    /** Teams whose name matches {@code term}, through the cache when there is one. */
    static List<String[]> searchTeams(Context c, String term) throws Exception {
        String cache = cacheUrl(c);
        if (!cache.isEmpty()) {
            try {
                JSONArray found = new JSONArray(get(cache + "/cari?q=" + URLEncoder.encode(term, "UTF-8").replace("+", "%20"), 1 << 20));
                List<String[]> out = new ArrayList<>();
                for (int i = 0; i < found.length(); i++) {
                    JSONObject t = found.getJSONObject(i);
                    if (t.optString("id").matches("\\d+")) out.add(new String[]{t.optString("id"), t.optString("name"), t.optString("league")});
                }
                return out;
            } catch (Exception cacheFailed) {
                // fall through to FotMob
            }
        }
        return searchTeams(term);
    }

    /** Teams whose name matches {@code term}: {id, name, league} each. */
    static List<String[]> searchTeams(String term) throws Exception {
        String url = FOTMOB_API + "search/suggest?term=" + URLEncoder.encode(term, "UTF-8").replace("+", "%20");
        JSONArray groups = new JSONArray(get(url, 1 << 20));
        List<String[]> out = new ArrayList<>();
        for (int g = 0; g < groups.length(); g++) {
            JSONArray suggestions = groups.getJSONObject(g).optJSONArray("suggestions");
            for (int i = 0; suggestions != null && i < suggestions.length(); i++) {
                JSONObject s = suggestions.getJSONObject(i);
                if (!"team".equals(s.optString("type"))) continue;
                String id = s.optString("id");
                boolean seen = false;
                for (String[] t : out) seen |= t[0].equals(id);
                if (!seen && id.matches("\\d+")) out.add(new String[]{id, s.optString("name"), s.optString("leagueName")});
            }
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
