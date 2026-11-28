package io.freemytv;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The Watchlist row: titles the owner picks on their computer (tools/suggest.py pushes watchlist.json to the inbox;
 * WatchlistInbox where adb can't reach it), resolved on TMDB through the same pipeline as the rows (backdrop, poster,
 * providers, ratings). Renders after Continue, hidden when empty, skipped in up/down nav when empty.
 * Sync: the JSON holds items[] + removed[]. Re-pushing the same list never resurrects a hold-OK removal;
 * an id back in items[] after being absent shows again; an id in removed[] stays removed; hold-OK removals
 * on the TV accumulate locally.
 */
final class Watchlist {
    private static Watchlist instance;

    static synchronized Watchlist get(Context c) {
        if (instance == null) instance = new Watchlist(c.getApplicationContext());
        return instance;
    }

    private final Context context;
    private final List<Recs.DataListener> listeners = new CopyOnWriteArrayList<>();
    private volatile List<Title> titles = Collections.emptyList();
    private volatile boolean fetching;
    private volatile long installedStamp;

    private Watchlist(Context c) {
        context = c;
        titles = readCache(orderKeys(), removedKeys());
    }

    void addListener(Recs.DataListener l) { listeners.add(l); }
    void removeListener(Recs.DataListener l) { listeners.remove(l); }

    /** The row's titles, in the JSON's order (unknown ids skipped silently). */
    List<Title> titles() { return titles; }

    /** Cheap when the inbox is empty (two directory listings): consume a pushed JSON, resolve, recheck the apps. */
    void refresh() {
        importInbox();
        resolveUnknown();
        Work.io(this::recheckInstalled);   // package lookups: never on the main thread
    }

    // MARK: - Files (private: survive reboot; the lists never go in git)

    private static final String NAME = "watchlist.json";

    /** Where tools/suggest.py pushes (the app's own external folder: adb can write there, no permission needed). */
    private static File inbox(Context c) {
        return c.getExternalFilesDir("watchlist");
    }

    /** Where WatchlistInbox puts what adb writes when it can't reach the external folder (Android 11, Fire OS 8). */
    static File privateInbox(Context c) {
        return new File(c.getFilesDir(), "inbox");
    }

    private File orderFile() { return new File(context.getFilesDir(), "watchlist-order.json"); }
    private File removedFile() { return new File(context.getFilesDir(), "watchlist-removed.json"); }
    private File cacheFile() { return new File(context.getFilesDir(), "watchlist-cache.json"); }
    private File lastFile() { return new File(context.getFilesDir(), "watchlist-last.json"); }

    /** For WatchlistInbox's status answer (no singleton needed there): key → "listed" or "removed". */
    static Map<String, String> status(Context c) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String k : readKeys(new File(c.getFilesDir(), "watchlist-order.json"))) out.put(k, "listed");
        for (String k : readKeys(new File(c.getFilesDir(), "watchlist-removed.json"))) out.put(k, "removed");
        return out;
    }

    private List<String> orderKeys() { return readKeys(orderFile()); }
    private Set<String> removedKeys() { return new HashSet<>(readKeys(removedFile())); }

    private static List<String> readKeys(File f) {
        List<String> out = new ArrayList<>();
        try {
            if (!f.isFile()) return out;
            byte[] b = new byte[(int) f.length()];
            try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                int n = 0, r;
                while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r;
                JSONArray a = new JSONArray(new String(b, 0, n, StandardCharsets.UTF_8));
                for (int i = 0; i < a.length(); i++) {
                    String k = keyOf(a.opt(i));
                    if (k != null && !out.contains(k)) out.add(k);
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private static void writeKeys(File f, List<String> keys) {
        try {
            JSONArray a = new JSONArray();
            for (String k : keys) a.put(k);
            byte[] b = a.toString().getBytes(StandardCharsets.UTF_8);
            File tmp = new File(f.getPath() + ".tmp");
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(tmp)) { out.write(b); }
            if (!tmp.renameTo(f)) AppLog.w("watchlist: couldn't save " + f.getName());
        } catch (Exception e) {
            AppLog.w("watchlist: couldn't save " + f.getName() + ": " + e.getMessage());
        }
    }

    // MARK: - Keys ("movie:603" / "tv:1396"): strings or {kind, id|tmdbId} objects in the JSON

    /** Normalizes one items[]/removed[] entry, or null (not a title we can look up). */
    static String keyOf(Object o) {
        if (o instanceof String) return valid((String) o);
        if (o instanceof JSONObject) {
            JSONObject j = (JSONObject) o;
            String kind = j.optString("kind", "movie");
            String id = j.has("id") ? j.optString("id") : j.optString("tmdbId");
            return valid(kind + ":" + id);
        }
        return null;
    }

    private static String valid(String key) {
        if (key == null) return null;
        int cut = key.indexOf(':');
        if (cut <= 0) return null;
        String kind = key.substring(0, cut).trim().toLowerCase(java.util.Locale.ROOT);
        String id = key.substring(cut + 1).trim();
        if ((!kind.equals("movie") && !kind.equals("tv")) || id.isEmpty()) return null;
        if (!id.matches("[0-9]+") && !id.matches("tt[0-9]+")) return null;
        return kind + ":" + id;
    }

    // MARK: - Import (consumes the pushed file, applies the sync rule)

    private void importInbox() {
        File[] cands = {new File(inbox(context) == null ? "" : inbox(context).getPath(), NAME),
                new File(privateInbox(context), NAME)};
        File newest = null;
        for (File f : cands) if (f.isFile() && (newest == null || f.lastModified() > newest.lastModified())) newest = f;
        if (newest == null) return;
        try {
            byte[] b = new byte[(int) newest.length()];
            try (java.io.FileInputStream in = new java.io.FileInputStream(newest)) {
                int n = 0, r;
                while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r;
            }
            JSONObject o = new JSONObject(new String(b, StandardCharsets.UTF_8));
            List<String> items = new ArrayList<>(), removed = new ArrayList<>();
            JSONArray a = o.optJSONArray("items"), gone = o.optJSONArray("removed");
            for (int i = 0; a != null && i < a.length(); i++) {
                String k = keyOf(a.opt(i));
                if (k != null && !items.contains(k)) items.add(k);
            }
            for (int i = 0; gone != null && i < gone.length(); i++) {
                String k = keyOf(gone.opt(i));
                if (k != null && !removed.contains(k)) removed.add(k);
            }
            Set<String> local = removedKeys();
            Set<String> last = new HashSet<>(readKeys(lastFile())); // items of the previously imported file
            Set<String> readded = new HashSet<>(items);
            readded.removeAll(last); // genuinely new since last import: re-add wins
            local.removeAll(readded); // same-file re-push resurrects nothing
            local.addAll(removed);    // ids in removed[] stay removed
            List<String> order = new ArrayList<>();
            for (String k : items) if (!local.contains(k)) order.add(k);
            writeKeys(removedFile(), new ArrayList<>(local));
            writeKeys(orderFile(), order);
            writeKeys(lastFile(), items);
            AppLog.w("watchlist: sync " + order.size() + " listed, " + local.size() + " removed");
        } catch (Exception e) {
            AppLog.w("watchlist: ignored " + newest.getName() + ": " + e.getMessage());
        }
        for (File f : cands) f.delete();   // consumed (newest wins when adb reached both inboxes)
    }

    /** Hold OK on a card: it leaves the row and stays out until a pushed JSON lists it in items[] again. */
    void remove(String key) {
        if (key == null) return;
        List<String> order = orderKeys();
        if (!order.remove(key)) return;
        Set<String> local = removedKeys();
        local.add(key);
        writeKeys(orderFile(), order);
        writeKeys(removedFile(), new ArrayList<>(local));
        List<Title> next = new ArrayList<>();
        for (Title t : titles) if (!t.key().equals(key)) next.add(t);
        titles = Collections.unmodifiableList(next);
        saveCache(next);
        notifyChanged();
    }

    // MARK: - Resolving (TMDB details like the rows; unknown ids skipped silently)

    private void resolveUnknown() {
        if (fetching || !Tmdb.hasKey()) return;
        List<String> order = orderKeys();
        Set<String> have = new HashSet<>();
        for (Title t : titles) have.add(t.key());
        List<String> missing = new ArrayList<>();
        for (String k : order) if (!have.contains(k)) missing.add(k);
        if (missing.isEmpty()) return;
        fetching = true;
        Work.io(() -> {
            try {
                installedStamp = Services.installedStamp(context);   // one scan fills the snapshot for the lookups
                for (int from = 0; from < missing.size(); from += 8) {
                    List<String> chunk = missing.subList(from, Math.min(missing.size(), from + 8));
                    Title[] done = new Title[chunk.size()];
                    List<Runnable> jobs = new ArrayList<>();
                    for (int i = 0; i < chunk.size(); i++) {
                        final int slot = i;
                        final String key = chunk.get(i);
                        jobs.add(() -> {
                            try {
                                done[slot] = fetch(key, new Net.Cancel());
                            } catch (Exception e) {
                                AppLog.w("watchlist: skipped " + key + ": " + e.getMessage());
                            }
                        });
                    }
                    Work.all(jobs);
                    Map<String, Title> fresh = new LinkedHashMap<>();
                    for (Title t : done) {
                        if (t == null) continue;
                        fresh.put(t.key(), t);
                    }
                    if (!fresh.isEmpty()) rebuild(fresh);
                }
            } finally {
                fetching = false;
            }
        });
    }

    /** Keeps the JSON's order; drops what the JSON no longer lists (or hold-OK removed meanwhile). */
    private synchronized void rebuild(Map<String, Title> fresh) {
        Set<String> gone = removedKeys();
        List<String> order = orderKeys();
        Map<String, Title> byKey = new LinkedHashMap<>();
        for (Title t : titles) byKey.put(t.key(), t);
        Catalog catalog = Catalog.get(context);
        for (String k : order) {
            if (byKey.containsKey(k) || !fresh.containsKey(k)) continue;
            byKey.put(k, fresh.get(k));
            for (Title t : catalog.known()) {   // details the rows already learned come along
                if (t.key().equals(k) && t.full) { byKey.put(k, t); break; }
            }
        }
        List<Title> next = new ArrayList<>();
        for (String k : order) {
            if (gone.contains(k)) continue;
            Title t = byKey.get(k);
            if (t != null) next.add(t);
        }
        titles = Collections.unmodifiableList(next);
        saveCache(next);
        notifyChanged();
    }

    /** One entry through TMDB: /find for IMDb ids, then the details (providers, ratings) like Catalog.fetch. */
    private Title fetch(String key, Net.Cancel c) throws Exception {
        int cut = key.indexOf(':');
        String kind = key.substring(0, cut);
        String raw = key.substring(cut + 1);
        int id;
        if (raw.startsWith("tt")) {
            JSONObject r = Tmdb.get("/find/" + raw + "?external_source=imdb_id&language=" + Tmdb.LANG, c);
            JSONArray list = r.optJSONArray(kind.equals("movie") ? "movie_results" : "tv_results");
            if (list == null || list.length() == 0) return null;
            id = list.getJSONObject(0).optInt("id");
            if (id == 0) return null;
        } else {
            id = Integer.parseInt(raw);
        }
        Title t = new Title();
        t.kind = kind;
        t.tmdbId = id;
        JSONObject o = Tmdb.get("/" + kind + "/" + id + "?language=" + Tmdb.LANG + "&append_to_response=watch/providers,external_ids", c);
        Tmdb.details(context, t, o);
        if (t.backdropPath.isEmpty() || t.title.isEmpty()) return null;
        return t;
    }

    /** The app set changed (installed or removed): flags and provider order worked out again. */
    private void recheckInstalled() {
        long now = Services.installedStamp(context);
        if (now == installedStamp) return;
        installedStamp = now;
        List<Title> next = new ArrayList<>();
        for (Title t : titles) {
            Title n = t.copy();
            Tmdb.refreshInstalled(context, n);
            next.add(n);
        }
        titles = Collections.unmodifiableList(next);
        saveCache(next);
        notifyChanged();
    }

    // MARK: - Disk (resolved titles, so the next start paints at once)

    private List<Title> readCache(List<String> order, Set<String> gone) {
        Map<String, Title> byKey = new LinkedHashMap<>();
        try {
            File f = cacheFile();
            if (f.isFile()) {
                byte[] b = new byte[(int) f.length()];
                try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                    int n = 0, r;
                    while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r;
                }
                JSONArray a = new JSONObject(new String(b, StandardCharsets.UTF_8)).optJSONArray("titles");
                for (int i = 0; a != null && i < a.length(); i++) {
                    JSONObject o = a.optJSONObject(i);
                    if (o == null) continue;
                    Title t = Title.fromJson(o);
                    byKey.put(t.key(), t);
                }
            }
        } catch (Exception ignored) {
        }
        List<Title> out = new ArrayList<>();
        for (String k : order) {
            if (gone.contains(k)) continue;
            Title t = byKey.get(k);
            if (t != null) out.add(t);
        }
        return Collections.unmodifiableList(out);
    }

    private void saveCache(List<Title> list) {
        try {
            JSONArray a = new JSONArray();
            for (Title t : list) a.put(t.toJson());
            byte[] b = new JSONObject().put("titles", a).toString().getBytes(StandardCharsets.UTF_8);
            File f = cacheFile(), tmp = new File(f.getPath() + ".tmp");
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(tmp)) { out.write(b); }
            if (!tmp.renameTo(f)) AppLog.w("watchlist: couldn't save the cache");
        } catch (Exception e) {
            AppLog.w("watchlist: couldn't save the cache: " + e.getMessage());
        }
    }

    private void notifyChanged() {
        Work.MAIN.post(() -> { for (Recs.DataListener l : listeners) l.onRows(); });
    }
}
