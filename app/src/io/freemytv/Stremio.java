package io.freemytv;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

/**
 * "Continue in Stremio": what is in progress in the user's Stremio library (api.strem.io datastoreGet, with the auth
 * key from config.properties; the key is never logged). Refreshed at most every 5 minutes, cached on disk.
 */
final class Stremio {
    private Stremio() {}

    private static final String API = "https://api.strem.io/api/datastoreGet";
    private static final long EVERY = 5 * 60_000L, RETRY = 2 * 60_000L;
    /** How many items are kept from the library. */
    static final int KEEP = 6;

    private static volatile List<ContinueItem> items = Collections.emptyList();
    private static volatile long at, failedAt;
    private static volatile boolean fetching, loaded;

    static boolean hasKey() {
        return !Config.STREMIO_AUTH_KEY.trim().isEmpty();
    }

    /** The saved items (read once from disk, then kept in memory). */
    static List<ContinueItem> items() {
        if (!loaded) load();
        return hasKey() ? items : Collections.<ContinueItem>emptyList();
    }

    /** Asks Stremio again if the list is older than 5 minutes (background); `done` runs on the main thread when it changed. */
    static void refreshIfStale(Runnable done) {
        if (!hasKey() || fetching) return;
        long now = System.currentTimeMillis();
        if (now >= at && now - at < EVERY) return;
        if (failedAt != 0 && now >= failedAt && now - failedAt < RETRY) return;
        fetching = true;
        final Net.Cancel mine = new Net.Cancel();
        running = mine;
        Work.io(() -> {
            try {
                String body = Net.postJson(API, request(Config.STREMIO_AUTH_KEY.trim()), "Stremio", mine);
                List<ContinueItem> list = parse(new JSONObject(body), System.currentTimeMillis());
                if (mine.isCancelled()) return;
                boolean changed = !same(items, list);
                items = Collections.unmodifiableList(list);
                at = System.currentTimeMillis();
                failedAt = 0;
                save(list);
                if (changed) Work.MAIN.post(done);
            } catch (Exception e) {
                if (mine.isCancelled()) return;
                failedAt = System.currentTimeMillis();
                // The message may name the host, never the key (it is in the body, not in any message).
                AppLog.w("stremio: " + e.getMessage());
            } finally {
                synchronized (Stremio.class) {
                    if (running == mine) { running = null; fetching = false; }
                }
            }
        });
    }

    private static Net.Cancel running;

    /** Cuts the request in flight (the home paused) and lets the next refresh start again. */
    static synchronized void cancel() {
        Net.Cancel c = running;
        running = null;
        fetching = false;
        if (c != null) c.cancel();
    }

    /** Same cards: title, time, progress and link. */
    static boolean same(List<ContinueItem> a, List<ContinueItem> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            ContinueItem x = a.get(i), y = b.get(i);
            if (!x.title.equals(y.title) || x.at != y.at || x.progress != y.progress || !x.deepLink.equals(y.deepLink)) return false;
        }
        return true;
    }

    /** The request body: all library items. */
    static String request(String authKey) throws org.json.JSONException {
        return new JSONObject().put("authKey", authKey).put("collection", "libraryItem").put("ids", new JSONArray()).put("all", true).toString();
    }

    // MARK: - Library sync (two-way with the Watchlist row; shapes verified against stremio-core's datastore code:
    // datastoreGet {authKey, collection:"libraryItem", ids, all} -> {result:[LibraryItem]}; datastorePut
    // {authKey, collection:"libraryItem", changes:[LibraryItem]} -> {success:{}}. Removals are puts with
    // removed:true and a fresh _mtime (core has no datastoreRemove); merges are last-writer-wins on _mtime.
    // LibraryItem has no watch-later flag, so the whole movie/series library is what syncs.

    /** datastorePut (additions and `removed:true` deletions alike). */
    private static final String PUT_API = "https://api.strem.io/api/datastorePut";

    /** One library entry that matters for the sync (present or removed). */
    static final class LibItem {
        String imdbId = "", name = "", type = "";   // type: "movie" or "series"
        boolean removed;
        long ctime, mtime;
    }

    /**
     * Every movie/series entry in a datastoreGet answer, removed ones included (their tombstones mirror both
     * ways). Pure: tools/TestData.java runs it with a fixture.
     */
    static List<LibItem> parseLibrary(JSONObject root) {
        List<LibItem> out = new ArrayList<>();
        JSONArray result = root.optJSONArray("result");
        for (int i = 0; result != null && i < result.length(); i++) {
            JSONObject o = result.optJSONObject(i);
            if (o == null) continue;
            String type = o.optString("type");
            if (!type.equals("movie") && !type.equals("series")) continue;
            String id = o.optString("_id");
            if (!id.startsWith("tt")) continue;
            LibItem e = new LibItem();
            e.imdbId = id;
            e.name = o.optString("name");
            e.type = type;
            e.removed = o.optBoolean("removed");
            e.ctime = time(o.optString("_ctime"), 0);
            e.mtime = time(o.optString("_mtime"), 0);
            out.add(e);
        }
        return out;
    }

    /** "2026-11-28T12:34:56Z" (UTC) for the _ctime/_mtime of the items we put. */
    static String iso(long ms) {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return f.format(new java.util.Date(ms));
    }

    /**
     * A library item to put: brand-new ones (`removed` false) and deletions (`removed` true, same shape with a
     * fresh _mtime so ours wins the merge). Matches stremio-core's LibraryItem JSON (posterShape "poster",
     * explicit nulls, behaviorHints). Pure: TestData checks it.
     */
    static JSONObject newLibraryItem(String imdbId, String name, String type, boolean removed, long nowMs)
            throws org.json.JSONException {
        JSONObject state = new JSONObject().put("lastWatched", JSONObject.NULL).put("timeWatched", 0).put("timeOffset", 0)
                .put("overallTimeWatched", 0).put("timesWatched", 0).put("flaggedWatched", 0).put("duration", 0)
                .put("video_id", JSONObject.NULL).put("watched", JSONObject.NULL).put("noNotif", false);
        JSONObject hints = new JSONObject().put("defaultVideoId", JSONObject.NULL).put("featuredVideoId", JSONObject.NULL)
                .put("hasScheduledVideos", false);
        String when = iso(nowMs);
        return new JSONObject().put("_id", imdbId).put("name", name).put("type", type).put("poster", JSONObject.NULL)
                .put("posterShape", "poster").put("removed", removed).put("temp", false)
                .put("_ctime", when).put("_mtime", when).put("state", state).put("behaviorHints", hints);
    }

    /** The datastorePut body for the items (never includes the key in any log: callers keep it out). */
    static String putRequest(String authKey, JSONArray changes) throws org.json.JSONException {
        return new JSONObject().put("authKey", authKey).put("collection", "libraryItem").put("changes", changes).toString();
    }

    /** The whole library (present and removed entries). Throws on a network or API error. */
    static JSONObject getLibrary(String authKey, Net.Cancel cancel) throws Exception {
        return new JSONObject(Net.postJson(API, request(authKey), "Stremio", cancel));
    }

    /** Puts the items; throws when the API answers with an error. */
    static void putLibrary(String authKey, List<JSONObject> changes, Net.Cancel cancel) throws Exception {
        JSONArray a = new JSONArray();
        for (JSONObject o : changes) a.put(o);
        JSONObject root = new JSONObject(Net.postJson(PUT_API, putRequest(authKey, a), "Stremio", cancel));
        JSONObject err = root.optJSONObject("error");
        if (err != null) throw new java.io.IOException("Stremio library: " + err.optString("message", "rejected"));
    }

    /** What each side must do so both end up the same (all sets hold imdb ids). Pure: TestData checks it. */
    static final class SyncPlan {
        Set<String> addLocal = new HashSet<>();    // new on Stremio (created at/after the first-sync marker): resolve into the row
        Set<String> pushUp = new HashSet<>();     // only local, never removed remotely: PUT it present
        Set<String> deleteRemote = new HashSet<>(); // removed locally, tracked, still present remotely: PUT it removed
        Set<String> tombstone = new HashSet<>();  // removed remotely, tracked, never listed locally: remember so it never resurrects
        Set<String> dropLocal = new HashSet<>();  // present locally, removed remotely, tracked: the owner deleted it there, drop it here too
    }

    /**
     * The merge (NEW-ADDS-ONLY on the pull side). Push: everything local that's missing remotely goes up. Pull:
     * only remote items created at/after `since` are adopted, so the owner's old unsynced library never floods the
     * row; `synced` (locally present or previously synced ids) gates adoption, remote deletion and local drops, so
     * old unsynced Stremio items are neither imported, deleted nor pushed. Re-adding on either side wins over
     * tombstones.
     */
    static SyncPlan plan(Set<String> local, Set<String> tombLocal, Set<String> remote, Set<String> tombRemote,
            Set<String> synced, Map<String, Long> remoteCtime, long since) {
        SyncPlan p = new SyncPlan();
        for (String id : remote) {
            if (local.contains(id) || tombLocal.contains(id)) continue;
            Long ct = remoteCtime.get(id);
            if (ct != null && ct >= since) p.addLocal.add(id);
        }
        // Never push up what Stremio removed: untracked, it's a pre-existing library item we leave alone;
        // tracked, the owner deleted it there, so it is dropped locally instead (dropLocal below).
        for (String id : local) if (!remote.contains(id) && !tombRemote.contains(id)) p.pushUp.add(id);
        for (String id : local) if (tombRemote.contains(id) && synced.contains(id)) p.dropLocal.add(id);
        for (String id : tombLocal) if (remote.contains(id) && synced.contains(id)) p.deleteRemote.add(id);
        for (String id : tombRemote) {
            if (!local.contains(id) && !tombLocal.contains(id) && synced.contains(id)) p.tombstone.add(id);
        }
        return p;
    }

    /**
     * Library items in progress, newest first (at most KEEP): not removed, with a watch position, not finished.
     * `root` is the API's answer: {"result": [libraryItem...]}. Pure: tools/TestData.java runs it with a fixture.
     */
    static List<ContinueItem> parse(JSONObject root, long now) {
        List<ContinueItem> out = new ArrayList<>();
        JSONArray result = root.optJSONArray("result");
        for (int i = 0; result != null && i < result.length(); i++) {
            JSONObject o = result.optJSONObject(i);
            if (o == null || o.optBoolean("removed")) continue;
            String type = o.optString("type");
            if (!type.equals("movie") && !type.equals("series")) continue;
            JSONObject state = o.optJSONObject("state");
            if (state == null) continue;
            long offset = state.optLong("timeOffset"), duration = state.optLong("duration");
            if (offset <= 0) continue;
            if (duration > 0 && offset >= duration * 0.95) continue;   // finished
            String id = o.optString("_id");
            if (id.isEmpty()) continue;
            ContinueItem c = new ContinueItem();
            c.title = o.optString("name");
            if (c.title.isEmpty()) continue;
            c.kind = type.equals("movie") ? "movie" : "tv";
            c.source = ContinueItem.SOURCE_STREMIO;
            c.sourceName = "Stremio";
            c.pkg = Services.STREMIO_PKG;
            c.imdbId = id.startsWith("tt") ? id : "";
            c.at = time(o.optString("_mtime"), now);
            c.remotePoster = o.optString("poster");
            if (c.imdbId.isEmpty()) {
                // Not an IMDb title (a Kitsu anime, a channel): the poster is all we have.
                c.remoteBackdrop = "";
            } else {
                c.remoteBackdrop = "https://images.metahub.space/background/medium/" + id + "/img";
                if (c.remotePoster.isEmpty()) c.remotePoster = "https://images.metahub.space/poster/medium/" + id + "/img";
            }
            c.progress = duration > 0 ? Math.max(0f, Math.min(1f, offset / (float) duration)) : 0f;
            String video = state.optString("video_id");
            int[] se = season(state, video);
            StringBuilder sub = new StringBuilder();
            if (type.equals("series") && se[0] > 0 && se[1] > 0) sub.append('S').append(se[0]).append(" E").append(se[1]).append(" · ");
            if (duration > 0) {
                long left = Math.max(1, (duration - offset + 59_999) / 60_000);
                sub.append(left >= 120 ? (left / 60) + " h " + (left % 60) + " min left" : left + " min left");
            } else {
                sub.append("Resume");
            }
            c.subtitle = sub.toString();
            c.deepLink = ContinueItem.stremioLink(type, id, type.equals("series") && !video.isEmpty() ? video : type.equals("movie") ? id : "");
            out.add(c);
        }
        Collections.sort(out, new Comparator<ContinueItem>() {
            @Override public int compare(ContinueItem a, ContinueItem b) { return Long.compare(b.at, a.at); }
        });
        while (out.size() > KEEP) out.remove(out.size() - 1);
        return out;
    }

    /** {season, episode} from the state, or from the video id "tt0944947:2:5"; 0 when unknown. */
    static int[] season(JSONObject state, String videoId) {
        int s = state.optInt("season"), e = state.optInt("episode");
        if ((s <= 0 || e <= 0) && videoId != null) {
            String[] p = videoId.split(":");
            if (p.length >= 3) {
                try {
                    s = Integer.parseInt(p[p.length - 2]);
                    e = Integer.parseInt(p[p.length - 1]);
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return new int[] {s, e};
    }

    /** "2026-10-23T19:04:11.123Z" → epoch ms (UTC); `fallback` if it doesn't read. */
    static long time(String iso, long fallback) {
        if (iso == null || iso.length() < 19) return fallback;
        try {
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US);
            f.setTimeZone(TimeZone.getTimeZone("UTC"));
            return f.parse(iso.substring(0, 19)).getTime();
        } catch (java.text.ParseException e) {
            return fallback;
        }
    }

    // MARK: - Disk (the card fields; the next start shows them before the network answers)

    private static SharedPreferences sp() {
        return Prefs.context().getSharedPreferences("stremio", Context.MODE_PRIVATE);
    }

    private static synchronized void load() {
        if (loaded) return;
        loaded = true;
        try {
            JSONArray a = new JSONArray(sp().getString("items", "[]"));
            List<ContinueItem> list = new ArrayList<>();
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                ContinueItem c = new ContinueItem();
                c.title = o.optString("t");
                c.kind = o.optString("k");
                c.source = ContinueItem.SOURCE_STREMIO;
                c.sourceName = "Stremio";
                c.pkg = Services.STREMIO_PKG;
                c.subtitle = o.optString("s");
                c.progress = (float) o.optDouble("p", 0);
                c.at = o.optLong("at");
                c.imdbId = o.optString("i");
                c.remoteBackdrop = o.optString("b");
                c.remotePoster = o.optString("po");
                c.deepLink = o.optString("d");
                list.add(c);
            }
            items = Collections.unmodifiableList(list);
            at = sp().getLong("at", 0);
        } catch (Exception ignored) {
        }
    }

    private static void save(List<ContinueItem> list) {
        try {
            JSONArray a = new JSONArray();
            for (ContinueItem c : list) {
                a.put(new JSONObject().put("t", c.title).put("k", c.kind).put("s", c.subtitle).put("p", c.progress).put("at", c.at)
                        .put("i", c.imdbId).put("b", c.remoteBackdrop).put("po", c.remotePoster).put("d", c.deepLink));
            }
            sp().edit().putString("items", a.toString()).putLong("at", at).apply();
        } catch (Exception ignored) {
        }
    }
}
