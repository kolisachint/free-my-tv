package io.freemytv;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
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
    /** Files mutate on the main thread (add/remove) and on Work.io (the sync's final merge): never at once. */
    private final Object fileLock = new Object();

    private Watchlist(Context c) {
        context = c;
        titles = readCache(orderKeys(), removedKeys());
    }

    void addListener(Recs.DataListener l) { listeners.add(l); }
    void removeListener(Recs.DataListener l) { listeners.remove(l); }

    /** The row's titles, in the JSON's order (unknown ids skipped silently). */
    List<Title> titles() { return titles; }

    /** True when the title with this key is on the row (the hero's + then shows a check). Main thread. */
    boolean has(String key) {
        if (key == null) return false;
        for (Title t : titles) if (key.equals(t.key())) return true;
        return false;
    }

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

    /** The row key for this title, or null (nothing we can look the title up by later). */
    static String keyFor(Title t) { return t == null ? null : valid(t.key()); }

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

    // MARK: - Stremio two-way sync (the owner's Library <=> this row)

    private volatile boolean stremioSyncing;

    /**
     * Pulls Stremio's library and mirrors both ways (background, silent): everything local goes up (first sync
     * pushes the whole row); only remote items created at/after the first sync come down, so the owner's old
     * library never floods the row. Removals mirror only for tracked items; re-adding wins. Called on every
     * home open. No token, no network, or any failure: the row quietly keeps its last copy. Never on the main thread.
     */
    private volatile long lastStremioSync;
    /** A sync costs two library reads: at most one every 5 min, however often the home opens. */
    private static final long STREMIO_SYNC_MS = 5 * 60_000L;

    void syncStremio() {
        if (!Stremio.hasKey() || stremioSyncing) return;
        long now = System.currentTimeMillis();
        if (now - lastStremioSync < STREMIO_SYNC_MS) return;
        lastStremioSync = now;
        stremioSyncing = true;
        Work.io(() -> {
            try {
                doSyncStremio();
            } finally {
                stremioSyncing = false;
            }
        });
    }

    /**
     * A hold-OK removal also leaves Stremio right away (the next sync would do it anyway: the tombstone in the
     * removed file says so). Silent; failures just wait for the next home open.
     */
    void mirrorRemoval(Title t) {
        if (t == null || !Stremio.hasKey()) return;
        final String name = t.title, kind = t.stremioKind(), key = t.key();
        final int tmdbId = t.tmdbId;
        String imdb = t.imdbId;
        if (imdb == null) imdb = "";
        final String known = imdb;
        Work.io(() -> {
            try {
                String id = known;
                if (id.isEmpty() && tmdbId != 0 && Tmdb.hasKey()) id = fetchImdb(key, new Net.Cancel());
                if (id == null || id.isEmpty()) return;
                if (!readIds(syncedFile()).contains(id)) {
                    AppLog.w("watchlist sync: " + id + " never synced: stays on Stremio");
                    return;   // old unsynced library item: the local tombstone is enough, never delete it there
                }
                rememberImdb(key, id);
                List<JSONObject> changes = new ArrayList<>();
                changes.add(Stremio.newLibraryItem(id, name, kind, true, System.currentTimeMillis()));
                Stremio.putLibrary(Config.STREMIO_AUTH_KEY.trim(), changes, new Net.Cancel());
                pushedDelete(id);   // pushed: if it shows up there again, that's a re-add, not our delete pending
                AppLog.w("watchlist sync: removal of " + id + " mirrored to Stremio");
            } catch (Exception e) {
                AppLog.w("watchlist sync: mirror removal: " + e.getMessage());
            }
        });
    }

    private File imdbFile() { return new File(context.getFilesDir(), "watchlist-imdb.json"); }
    private File pushedFile() { return new File(context.getFilesDir(), "watchlist-stremio-deleted.json"); }
    private File syncedFile() { return new File(context.getFilesDir(), "watchlist-stremio-synced.json"); }
    private File firstSyncFile() { return new File(context.getFilesDir(), "watchlist-stremio-first.json"); }

    /** Clock slack for the new-adds gate (server _ctime vs the TV's clock). */
    private static final long SYNC_SLACK_MS = 5 * 60_000L;

    /**
     * First-sync marker (ms, written at the first sync). Only remote items created at/after it are adopted.
     * 0 when no sync has run yet. A legacy empty marker falls back to the file's own creation time.
     */
    private long firstSyncMarker() {
        File f = firstSyncFile();
        if (!f.isFile()) return 0;
        try {
            byte[] b = new byte[(int) f.length()];
            try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                int n = 0, r;
                while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r;
                long v = Long.parseLong(new String(b, 0, n, StandardCharsets.UTF_8).trim());
                if (v > 0) return v;
            }
        } catch (Exception ignored) {
        }
        long v = f.lastModified();
        return v > 0 ? v : 0;
    }

    private void writeFirstSyncMarker(long ms) {
        try {
            File f = firstSyncFile(), tmp = new File(f.getPath() + ".tmp");
            byte[] b = String.valueOf(ms).getBytes(StandardCharsets.UTF_8);
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(tmp)) { out.write(b); }
            if (!tmp.renameTo(f)) AppLog.w("watchlist: couldn't save the first-sync marker");
        } catch (Exception e) {
            AppLog.w("watchlist: couldn't save the first-sync marker: " + e.getMessage());
        }
    }

    private void doSyncStremio() {
        String authKey = Config.STREMIO_AUTH_KEY.trim();
        if (authKey.isEmpty()) return;
        Net.Cancel cancel = new Net.Cancel();
        List<Stremio.LibItem> lib;
        try {
            lib = Stremio.parseLibrary(Stremio.getLibrary(authKey, cancel));
        } catch (Exception e) {
            AppLog.w("watchlist sync: pull: " + e.getMessage());
            return;
        }
        Map<String, Stremio.LibItem> remoteMeta = new LinkedHashMap<>();
        Set<String> remote = new HashSet<>(), tombRemote = new HashSet<>();
        for (Stremio.LibItem e : lib) {
            remoteMeta.put(e.imdbId, e);
            if (e.removed) tombRemote.add(e.imdbId); else remote.add(e.imdbId);
        }
        Map<String, String> imdbMap = readImdbMap();
        List<String> order = orderKeys();
        List<String> tombKeys = new ArrayList<>(removedKeys());
        // Local keys to imdb ids (tt keys carry theirs; resolved titles and the saved map know the rest).
        Set<String> local = new HashSet<>(), tombLocal = new HashSet<>();
        Map<String, String> keyOfImdb = new HashMap<>(), imdbOfTombKey = new HashMap<>();
        List<String> unknown = new ArrayList<>();
        for (String key : order) {
            String imdb = imdbOf(key, imdbMap);
            if (imdb == null) unknown.add(key); else { local.add(imdb); keyOfImdb.put(imdb, key); }
        }
        for (String key : tombKeys) {
            String imdb = imdbOf(key, imdbMap);
            if (imdb == null) unknown.add(key); else { tombLocal.add(imdb); imdbOfTombKey.put(key, imdb); }
        }
        // The unknown ones via TMDB external_ids (a few at a time); failures stay local-only this round.
        if (!unknown.isEmpty() && Tmdb.hasKey()) {
            Map<String, String> found = new LinkedHashMap<>();
            List<Runnable> jobs = new ArrayList<>();
            for (String key : unknown) {
                jobs.add(() -> {
                    try {
                        String imdb = fetchImdb(key, cancel);
                        if (imdb != null) { synchronized (found) { found.put(key, imdb); } }
                    } catch (Exception e) {
                        AppLog.w("watchlist sync: no imdb for " + key + ": " + e.getMessage());
                    }
                });
            }
            Work.all(jobs);
            for (Map.Entry<String, String> e : found.entrySet()) {
                imdbMap.put(e.getKey(), e.getValue());
                if (order.contains(e.getKey())) { local.add(e.getValue()); keyOfImdb.put(e.getValue(), e.getKey()); }
                else { tombLocal.add(e.getValue()); imdbOfTombKey.put(e.getKey(), e.getValue()); }
            }
            if (!found.isEmpty()) writeImdbMap(imdbMap);
        }
        if (cancel.isCancelled()) return;
        // NEW-ADDS-ONLY gate: only remote items created at/after the first sync are adopted. Items already
        // listed locally stay regardless; the owner's old unsynced library is neither imported nor deleted.
        long marker = firstSyncMarker();
        boolean first = marker <= 0;
        if (first) marker = System.currentTimeMillis();
        Map<String, Long> remoteCtime = new LinkedHashMap<>();
        for (Stremio.LibItem e : lib) if (!e.removed) remoteCtime.put(e.imdbId, e.ctime);
        Set<String> synced = new HashSet<>(readIds(syncedFile()));
        Stremio.SyncPlan p = Stremio.plan(local, tombLocal, remote, tombRemote, synced, remoteCtime, marker - SYNC_SLACK_MS);
        Set<String> pushed = new HashSet<>(readIds(pushedFile()));
        // Re-added on the Stremio side wins: tombstoned here, our deletion already pushed, present there again.
        Set<String> readded = new HashSet<>(p.deleteRemote);
        readded.retainAll(pushed);
        p.deleteRemote.removeAll(readded);
        long now = System.currentTimeMillis();
        Map<String, Title> byKey = new LinkedHashMap<>();
        for (Title t : titles) byKey.put(t.key(), t);
        List<JSONObject> changes = new ArrayList<>();
        Set<String> pushedNow = new HashSet<>();
        // Push: everything local that Stremio doesn't list (on the first sync, that's the one-time push of the row).
        for (String imdb : p.pushUp) {
            String key = keyOfImdb.get(imdb);
            Title t = key == null ? null : byKey.get(key);
            try {
                if (t == null && key != null) t = fetch(key, cancel);
                if (t == null) continue;
                if (t.title.isEmpty()) continue;
                changes.add(Stremio.newLibraryItem(imdb, t.title, t.stremioKind(), false, now));
                pushedNow.add(imdb);
            } catch (Exception e) {
                AppLog.w("watchlist sync: no details for " + key + ": " + e.getMessage());
            }
        }
        // Delete remotely what was removed here (name/type come from Stremio's own copy).
        for (String imdb : p.deleteRemote) {
            Stremio.LibItem e = remoteMeta.get(imdb);
            if (e == null) continue;
            try {
                changes.add(Stremio.newLibraryItem(imdb, e.name.isEmpty() ? imdb : e.name, e.type, true, now));
            } catch (Exception e2) {
                AppLog.w("watchlist sync: tombstone for " + imdb + ": " + e2.getMessage());
            }
        }
        boolean pushedOk = true;
        if (!changes.isEmpty()) {
            try {
                Stremio.putLibrary(authKey, changes, cancel);
            } catch (Exception e) {
                pushedOk = false;   // the pull below still applies: it mirrors what the server just told us
                AppLog.w("watchlist sync: push: " + e.getMessage());
            }
        }
        if (pushedOk) {
            for (String imdb : p.deleteRemote) pushed.add(imdb);
            for (String imdb : pushedNow) { pushed.remove(imdb); synced.add(imdb); }   // up there now: tracked
            writeIds(pushedFile(), pushed);
            writeIds(syncedFile(), synced);
            if (first) writeFirstSyncMarker(marker);
        }
        // Canonical keys for the pull (numeric TMDB ids: what Title.key(), the cache and rebuild match).
        // A raw type:tt key would never match its resolved title, so resolve it now, off the lock (fetch()
        // hits the network); unresolvable ones are skipped and retried next sync.
        Map<String, String> pullKey = new LinkedHashMap<>();
        for (String imdb : p.addLocal) {
            Stremio.LibItem e = remoteMeta.get(imdb);
            String key = ((e != null && "series".equals(e.type)) ? "tv:" : "movie:") + imdb;
            if (imdb.startsWith("tt") && Tmdb.hasKey()) {
                try {
                    Title t = fetch(key, cancel);
                    if (t == null || t.key().isEmpty()) {
                        AppLog.w("watchlist sync: no TMDB details for " + imdb + "; retry next time");
                        continue;
                    }
                    key = t.key();
                } catch (Exception ex) {
                    AppLog.w("watchlist sync: no TMDB details for " + imdb + ": " + ex.getMessage());
                    continue;
                }
            }
            pullKey.put(imdb, key);
        }
        if (cancel.isCancelled()) return;
        // The merge runs under fileLock on the files as they are NOW, so a hold-OK removal or a + add on the TV
        // while the network ran never loses to this sync's stale snapshot (deltas only, never a wholesale write).
        boolean changed;
        Set<String> pulled = new HashSet<>();
        synchronized (fileLock) {
            List<String> next = new ArrayList<>(orderKeys());
            Set<String> removed = new HashSet<>(removedKeys());
            Set<String> localNow = new HashSet<>();
            Map<String, String> keyOfNow = new HashMap<>();
            for (String key : next) {
                String imdb = imdbOf(key, imdbMap);
                if (imdb != null) { localNow.add(imdb); keyOfNow.put(imdb, key); }
            }
            changed = false;
            for (Map.Entry<String, String> pe : pullKey.entrySet()) {
                if (!next.contains(pe.getValue()) && !removed.contains(pe.getValue())) {
                    next.add(pe.getValue());
                    pulled.add(pe.getKey());
                    changed = true;
                }
            }
            // Remote removals become local tombstones (never listed again until re-added anywhere).
            for (String imdb : p.tombstone) {
                Stremio.LibItem e = remoteMeta.get(imdb);
                String key = (e != null && "series".equals(e.type) ? "tv:" : "movie:") + imdb;
                if (next.remove(key)) changed = true;
                if (removed.add(key)) changed = true;
            }
            // Adopted remote deletions: the owner removed them in Stremio after we synced them.
            for (String imdb : p.dropLocal) {
                String key = keyOfNow.get(imdb);
                if (key == null) continue;
                if (next.remove(key)) changed = true;
                if (removed.add(key)) changed = true;
                if (synced.remove(imdb)) changed = true;   // adopted: no longer tracked as present
            }
            // Re-added on the Stremio side: back in the row, tombstones cleared both sides.
            for (String imdb : readded) {
                for (Map.Entry<String, String> e : imdbOfTombKey.entrySet()) {
                    if (!e.getValue().equals(imdb)) continue;
                    if (removed.remove(e.getKey())) changed = true;
                    if (!next.contains(e.getKey())) { next.add(e.getKey()); changed = true; }
                }
                pushed.remove(imdb);
            }
            // Re-added locally (it stays both sides): any tombstone for the same title goes.
            for (String imdb : localNow) {
                for (String key : new ArrayList<>(removed)) {
                    String m = imdbOf(key, imdbMap);
                    if (imdb.equals(m)) { removed.remove(key); changed = true; }
                }
                pushed.remove(imdb);
            }
            if (!readded.isEmpty() || !p.pushUp.isEmpty()) writeIds(pushedFile(), pushed);
            if (changed) {
                if (!pulled.isEmpty()) synced.addAll(pulled);   // pulled: tracked now
                if (!pulled.isEmpty() || !p.dropLocal.isEmpty()) writeIds(syncedFile(), synced);
                writeKeys(removedFile(), new ArrayList<>(removed));
                writeKeys(orderFile(), next);
                AppLog.w("watchlist sync: +" + p.addLocal.size() + " new from Stremio, +" + pushedNow.size()
                        + " up, -" + p.deleteRemote.size() + " remote, " + p.tombstone.size() + " tombstoned, -"
                        + p.dropLocal.size() + " adopted");
            }
        }
        if (changed) refresh();   // resolves the new keys, drops what's gone, rechecks the apps (off the lock)
    }

    /** The imdb id for a local key (null: unknown yet). Titles, tt keys and the saved map know it. */
    private String imdbOf(String key, Map<String, String> map) {
        int cut = key.indexOf(':');
        if (cut > 0 && key.substring(cut + 1).startsWith("tt")) return key.substring(cut + 1);
        String saved = map.get(key);
        if (saved != null && !saved.isEmpty()) return saved;
        for (Title t : titles) if (t.key().equals(key) && t.imdbId != null && !t.imdbId.isEmpty()) return t.imdbId;
        return null;
    }

    /** TMDB external_ids for a numeric key (null when TMDB has none). Blocking: call it off the main thread. */
    private String fetchImdb(String key, Net.Cancel c) throws Exception {
        int cut = key.indexOf(':');
        if (cut <= 0) return null;
        String raw = key.substring(cut + 1);
        if (raw.startsWith("tt")) return raw;
        if (!raw.matches("[0-9]+")) return null;
        String id = Tmdb.get("/" + key.substring(0, cut) + "/" + raw + "/external_ids", c).optString("imdb_id");
        return id.isEmpty() ? null : id;
    }

    private Map<String, String> readImdbMap() {
        Map<String, String> out = new LinkedHashMap<>();
        try {
            File f = imdbFile();
            if (!f.isFile()) return out;
            byte[] b = new byte[(int) f.length()];
            try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                int n = 0, r;
                while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r;
            }
            JSONObject o = new JSONObject(new String(b, StandardCharsets.UTF_8));
            java.util.Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String k = it.next();
                if (keyOf(k) != null) out.put(k, o.optString(k));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private void writeImdbMap(Map<String, String> map) {
        try {
            JSONObject o = new JSONObject();
            for (Map.Entry<String, String> e : map.entrySet()) o.put(e.getKey(), e.getValue());
            byte[] b = o.toString().getBytes(StandardCharsets.UTF_8);
            File f = imdbFile(), tmp = new File(f.getPath() + ".tmp");
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(tmp)) { out.write(b); }
            if (!tmp.renameTo(f)) AppLog.w("watchlist: couldn't save the imdb map");
        } catch (Exception e) {
            AppLog.w("watchlist: couldn't save the imdb map: " + e.getMessage());
        }
    }

    private void rememberImdb(String key, String imdb) {
        try {
            Map<String, String> map = readImdbMap();
            if (imdb.equals(map.get(key))) return;
            map.put(key, imdb);
            writeImdbMap(map);
        } catch (Exception ignored) {
        }
    }

    private void pushedDelete(String imdb) {
        try {
            Set<String> pushed = new HashSet<>(readIds(pushedFile()));
            if (pushed.add(imdb)) writeIds(pushedFile(), pushed);
        } catch (Exception ignored) {
        }
    }

    /** Ids (imdb) too raw for readKeys (which only keeps row keys): the synced and pushed-delete sets. */
    private static List<String> readIds(File f) {
        List<String> out = new ArrayList<>();
        try {
            if (!f.isFile()) return out;
            byte[] b = new byte[(int) f.length()];
            try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                int n = 0, r;
                while (n < b.length && (r = in.read(b, n, b.length - n)) > 0) n += r;
                JSONArray a = new JSONArray(new String(b, 0, n, StandardCharsets.UTF_8));
                for (int i = 0; i < a.length(); i++) {
                    String id = a.optString(i);
                    if (!id.isEmpty() && !out.contains(id)) out.add(id);
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private static void writeIds(File f, java.util.Collection<String> ids) {
        try {
            JSONArray a = new JSONArray();
            for (String id : ids) a.put(id);
            byte[] b = a.toString().getBytes(StandardCharsets.UTF_8);
            File tmp = new File(f.getPath() + ".tmp");
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(tmp)) { out.write(b); }
            if (!tmp.renameTo(f)) AppLog.w("watchlist: couldn't save " + f.getName());
        } catch (Exception e) {
            AppLog.w("watchlist: couldn't save " + f.getName() + ": " + e.getMessage());
        }
    }

    /**
     * The hero's + button: the title joins the front of the row (already listed: false, nothing changes).
     * A tombstone for it goes (re-adding wins, like everywhere else); the next Stremio sync pushes it up.
     */
    boolean add(Title t) {
        if (t == null) return false;
        String key = valid(t.key());
        if (key == null) return false;
        synchronized (fileLock) {
            List<String> order = orderKeys();
            if (order.contains(key)) return false;
            order.add(0, key);
            Set<String> removed = removedKeys();
            if (removed.remove(key)) writeKeys(removedFile(), new ArrayList<>(removed));
            writeKeys(orderFile(), order);
            if (t.imdbId != null && !t.imdbId.isEmpty()) rememberImdb(key, t.imdbId);
        }
        List<Title> next = new ArrayList<>();
        next.add(t);
        for (Title old : titles) if (!old.key().equals(key)) next.add(old);
        titles = Collections.unmodifiableList(next);
        saveCache(next);
        notifyChanged();
        return true;
    }

    /** Hold OK on a card: it leaves the row and stays out until a pushed JSON lists it in items[] again. */
    void remove(String key) {
        if (key == null) return;
        synchronized (fileLock) {
            List<String> order = orderKeys();
            if (!order.remove(key)) return;
            Set<String> local = removedKeys();
            local.add(key);
            writeKeys(orderFile(), order);
            writeKeys(removedFile(), new ArrayList<>(local));
        }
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
