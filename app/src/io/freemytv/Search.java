package io.freemytv;

import android.content.Context;
import android.os.Process;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Search: the titles on the TV already in memory (instant, no network), TMDB's /search/multi and Stremio's Cinemeta
 * search (both at once), plus the apps on the TV whose name matches. The caller debounces (~250 ms after the last key)
 * or searches at once (Enter).
 *
 * Text first: the apps and the titles on the TV answer at once, then each network source merges into the same list as
 * it arrives (one answer per arrival). Then each title's ways to watch arrive in parallel, one answer each; the last one
 * is final (partial false). A Cinemeta-only title first gets its TMDB id (/find by IMDb id). If TMDB fails, the Cinemeta
 * titles still show with their pictures. The work runs on POOL, its own 4 threads (never Work.io, so the home's rows and
 * recs can't starve it); nothing on POOL waits for another POOL job. A query has one deadline (DEADLINE_MS, on the main
 * thread): when it passes, what is there is answered as final and the requests in flight are cut. A newer query() or
 * cancel() cuts the one running.
 *
 * Caches (memory only): the last 20 /search/multi answers by query, the last 60 detailed titles by kind:id. The
 * installed apps are read on POOL (warm on open, again after a package change), never on the main thread.
 */
final class Search {
    private Search() {}

    /** An installed app whose name matched. */
    static final class AppMatch {
        final String pkg, label;

        AppMatch(String pkg, String label) {
            this.pkg = pkg;
            this.label = label;
        }
    }

    static final class Result {
        String query = "";
        List<Title> titles = new ArrayList<>();     // at most 10, best first
        List<AppMatch> apps = new ArrayList<>();    // best first
        boolean partial;                            // more is coming for this query (the ways to watch); a final Result follows
        boolean failed;                             // TMDB and Cinemeta both failed and the TV has no title for it (titles is empty then)
    }

    interface Callback { void onResult(Result result); }

    private static final int MAX_TITLES = 10, MULTI_CACHE = 20, DETAIL_CACHE = 60;
    /** Tighter than the home's 8 s / 15 s: a slow TMDB shows "No connection" sooner. */
    private static final int CONNECT_MS = 4000, READ_MS = 6000;
    /** A whole query, from the keys to the final answer. */
    private static final long DEADLINE_MS = 15_000L;
    private static final int MIN_NOW = 2, MIN_TYPED = 3;
    /** TMDB's request and its one retry, together: a hung connect fails in about 5 s (4 s, then the retry's 1 s connect). */
    private static final long TMDB_CAP_MS = 5000L;
    private static final int RETRY_CONNECT_MS = 1000, RETRY_MIN_MS = 1000;
    /** A network source: still waiting, answered, or failed (the request errored, or the deadline passed first). */
    private static final int PENDING = 0, OK = 1, FAILED = 2;

    /** Search's own 4 daemon threads at the default priority (not background): TMDB and the two Cinemeta jobs, and a spare for details. */
    private static final ThreadPoolExecutor POOL = new ThreadPoolExecutor(4, 4, 20, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(), r -> {
                Thread t = new Thread(() -> {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT);
                    r.run();
                }, "fmtv-search");
                t.setDaemon(true);
                return t;
            });

    static { POOL.allowCoreThreadTimeOut(true); }

    /** The query on screen (or on its way): the only one whose answers are posted. Main thread only, read by POOL. */
    private static volatile Run running;
    // The last /search/multi answers by exact query (raw JSON, memory only): retyping never hits the network.
    private static final LinkedHashMap<String, String> MULTI = new LinkedHashMap<String, String>(32, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, String> e) { return size() > MULTI_CACHE; }
    };
    // Detailed titles (with their ways to watch) by kind:id. Installed flags are re-read on every hit.
    private static final LinkedHashMap<String, Title> DETAILS = new LinkedHashMap<String, Title>(96, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Title> e) { return size() > DETAIL_CACHE; }
    };

    /** A title from one source, as the merge sees it. `t` becomes its detailed copy when the details arrive. */
    private static final class Hit {
        static final int TMDB = 0, LOCAL = 1, CINEMETA = 2;   // the order of the sources within a score band
        Title t;
        final int score, source, order;   // score: Fuzzy (0 = no match); order: its place in its own source
        boolean queued;                   // its details are queued or done (lock held)

        Hit(Title t, int score, int source, int order) {
            this.t = t;
            this.score = score;
            this.source = source;
            this.order = order;
        }
    }

    /** Matches first, then the score bands (300 apart, the higher first), then the source, then the source's own order. */
    private static final Comparator<Hit> BEST = (a, b) -> {
        if ((a.score > 0) != (b.score > 0)) return a.score > 0 ? -1 : 1;
        if (band(a.score) != band(b.score)) return band(b.score) - band(a.score);
        if (a.source != b.source) return a.source - b.source;
        return a.order - b.order;
    };

    /** One query: its state changes under its own lock (POOL threads and the deadline on the main thread meet here). */
    private static final class Run {
        final Context app;
        final String text;
        final Callback cb;
        final Net.Cancel cancel = new Net.Cancel(CONNECT_MS, READ_MS);
        final Runnable deadline = this::expire;
        List<AppMatch> apps = new ArrayList<>();
        final List<Hit> hits = new ArrayList<>();   // every source's titles so far (merge() picks the list)
        List<Hit> shown = new ArrayList<>();        // the merged list's hits (at most MAX_TITLES): the ones whose details are fetched
        List<Title> top = new ArrayList<>();        // the merged list, as the last answer showed it
        int tmdb = PENDING, cinemeta = PENDING;
        int cinemetaLeft = 2;                       // Cinemeta's movie and show jobs still to answer
        int left;                                   // jobs still to come: the sources, then each shown title's details
        Net.Cancel retry;                           // TMDB's one retry, cut with the query
        boolean done;

        Run(Context app, String text, Callback cb) {
            this.app = app;
            this.text = text;
            this.cb = cb;
        }

        /** Posts the answer so far (lock held). `last` ends the query. */
        void give(boolean last) {
            if (done) return;
            if (last) {
                done = true;
                Work.MAIN.removeCallbacks(deadline);
            }
            merge();
            Result r = new Result();
            r.query = text;
            r.apps = new ArrayList<>(apps);
            r.titles = new ArrayList<>(top);
            r.partial = !last;
            r.failed = tmdb == FAILED && cinemeta == FAILED && top.isEmpty();
            Work.MAIN.post(() -> { if (running == this) cb.onResult(r); });
        }

        /**
         * The titles of every source, best first, a title once (one with the same IMDb id, TMDB id, or name and year;
         * the detailed copy wins), at most MAX_TITLES (lock held).
         */
        void merge() {
            List<Hit> sorted = new ArrayList<>(hits);
            Collections.sort(sorted, BEST);
            Map<String, Integer> at = new HashMap<>();
            List<Hit> out = new ArrayList<>();
            for (Hit h : sorted) {
                List<String> keys = keys(h.t);
                Integer slot = null;
                for (String k : keys) if (slot == null) slot = at.get(k);
                if (slot == null) {
                    slot = out.size();
                    out.add(h);
                } else if (h.t.detailed && !out.get(slot).t.detailed) {
                    out.set(slot, h);
                }
                for (String k : keys) at.put(k, slot);
            }
            shown = out.size() > MAX_TITLES ? new ArrayList<>(out.subList(0, MAX_TITLES)) : out;
            top = new ArrayList<>();
            for (Hit h : shown) top.add(h.t);
        }

        /** Cuts this query's requests, the TMDB retry too (any thread). */
        synchronized void cut() {
            cancel.cancel();
            if (retry != null) retry.cancel();
        }

        /** A title from Cinemeta or the TV is already in (lock held). */
        boolean hasTitles() {
            for (Hit h : hits) if (h.source != Hit.TMDB) return true;
            return false;
        }

        /** A TMDB title with this IMDb id is already in (lock held). */
        boolean inTmdb(Title t) {
            if (t.imdbId.isEmpty()) return false;
            for (Hit h : hits) if (h.source == Hit.TMDB && t.imdbId.equals(h.t.imdbId)) return true;
            return false;
        }

        /**
         * Queues the details of the shown titles that have none yet, top first (lock held; the local titles have none to
         * fetch). Called before each answer, so `left` counts them before the query can end. A title pushed out of the
         * list before its job starts is skipped then (see detailed).
         */
        void queueDetails() {
            merge();
            for (Hit h : shown) {
                if (h.source == Hit.LOCAL || h.queued) continue;
                h.queued = true;
                left++;
                POOL.execute(() -> detailed(this, h));
            }
        }

        /** The deadline (main thread): the requests are cut, and what is there is the answer. */
        void expire() {
            synchronized (this) {
                if (done) return;
                cut();
                if (tmdb == PENDING) tmdb = FAILED;
                if (cinemeta == PENDING) cinemeta = FAILED;
                left = 0;
                give(true);
            }
        }
    }

    /**
     * Runs the search on POOL and calls `cb` on the main thread with the answers, unless a newer query() or cancel()
     * came first (then never). `now` (Enter, voice, the chips) searches from 2 letters; typing waits for 3. Shorter
     * queries answer at once with the app matches only.
     */
    static void query(Context c, String q, boolean now, Callback cb) {
        final String text = q == null ? "" : q.trim();
        cancel();
        Run run = new Run(c.getApplicationContext(), text, cb);
        running = run;
        Work.MAIN.postDelayed(run.deadline, DEADLINE_MS);
        POOL.execute(() -> search(run, now));
    }

    /** Cuts the running query (the search screen closed, or a newer query replaces it). Main thread. */
    static void cancel() {
        Run old = running;
        running = null;
        if (old == null) return;
        Work.MAIN.removeCallbacks(old.deadline);
        old.cut();
    }

    /**
     * POOL: the apps and the titles on the TV (answered at once), then TMDB and Cinemeta (each on its own POOL job, and
     * each title's details after its source answers).
     */
    private static void search(Run run, boolean now) {
        if (run.cancel.isCancelled()) return;
        try {
            List<AppMatch> apps = apps(run.app, run.text);
            boolean net = run.text.length() >= (now ? MIN_NOW : MIN_TYPED);
            List<Hit> local = net ? localHits(run.app, run.text) : new ArrayList<>();
            synchronized (run) {
                if (run.done) return;
                run.apps = apps;
                run.hits.addAll(local);
                if (!net) {
                    run.give(true);
                    return;
                }
                // Without a TMDB key TMDB is failed from the start; Cinemeta needs no key and still answers.
                run.left = Tmdb.hasKey() ? 3 : 2;
                if (!Tmdb.hasKey()) run.tmdb = FAILED;
                run.give(false);   // the apps and the titles on the TV: on screen now
                if (Tmdb.hasKey()) POOL.execute(() -> tmdbSource(run));
                POOL.execute(() -> cinemetaSource(run, true));
                POOL.execute(() -> cinemetaSource(run, false));
            }
        } catch (Throwable e) {
            if (run.cancel.isCancelled()) return;
            AppLog.w("search '" + run.text.length() + " letters' failed: " + e);
            synchronized (run) {
                if (run.done) return;
                run.tmdb = run.cinemeta = FAILED;
                run.left = 0;
                run.give(true);
            }
        }
    }

    /** POOL: TMDB's /search/multi, then the details of the titles shown. */
    private static void tmdbSource(Run run) {
        if (run.cancel.isCancelled()) return;
        List<Hit> found = null;
        try {
            found = tmdbHits(run.text, multi(run, run.text));
        } catch (Throwable e) {
            if (!run.cancel.isCancelled()) AppLog.w("search: TMDB: " + e);
        }
        synchronized (run) {
            if (run.done) return;
            run.left--;
            run.tmdb = found == null ? FAILED : OK;
            if (found != null) run.hits.addAll(found);
            run.queueDetails();
            run.give(run.left == 0);
        }
    }

    /** POOL: Cinemeta's movies or shows matching the text (one job each, side by side), then the details of the titles shown. */
    private static void cinemetaSource(Run run, boolean movie) {
        if (run.cancel.isCancelled()) return;
        List<Hit> found = null;
        try {
            found = cinemeta(run.app, run.text, movie, run.cancel);
        } catch (Throwable e) {
            if (!run.cancel.isCancelled()) AppLog.w("search: Cinemeta: " + e);
        }
        synchronized (run) {
            if (run.done) return;
            run.left--;
            run.cinemetaLeft--;
            if (found != null) {
                run.cinemeta = OK;
                run.hits.addAll(found);
            } else if (run.cinemetaLeft == 0 && run.cinemeta == PENDING) {
                run.cinemeta = FAILED;   // both kinds failed (one that answered keeps it OK)
            }
            run.queueDetails();
            run.give(run.left == 0);
        }
    }

    /**
     * POOL: one title's details (a Cinemeta-only title gets its TMDB id first, unless TMDB already has its IMDb id), then
     * its place in the list and a new answer. A title TMDB can't resolve, or whose details fail, stays as it was (its
     * Cinemeta picture, no ways to watch). A title no longer in the list, a cut query's job, returns before any request.
     */
    private static void detailed(Run run, Hit hit) {
        if (run.cancel.isCancelled()) return;
        Title out = null;
        boolean wanted, canResolve;
        synchronized (run) {
            wanted = run.shown.contains(hit);
            canResolve = run.tmdb != FAILED && Tmdb.hasKey() && !run.inTmdb(hit.t);
        }
        try {
            if (wanted && !run.cancel.isCancelled()) {
                out = hit.t.tmdbId != 0 ? hit.t : canResolve ? resolve(hit.t, run.cancel) : null;
                if (out != null) out = detail(run.app, out, run.cancel);
                if (out != null && out.detailed) Catalog.get(run.app).remember(out);
            }
        } catch (Throwable e) {
            if (!run.cancel.isCancelled()) AppLog.w("search: details " + hit.t.key() + ": " + e.getMessage());
        }
        synchronized (run) {
            if (run.done) return;
            if (out != null) hit.t = out;
            if (!wanted) hit.queued = false;   // queued again if it is shown later
            run.left--;
            run.queueDetails();
            run.give(run.left == 0);
        }
    }

    /**
     * The titles on the TV already in memory that match the text (no network): the home rows, the titles looked up or
     * remembered, the details cache. Their installed flags are read again for the matches only. Their own order: the
     * better match, then the higher rating (the details cache keeps whatever was searched before: "interstell" puts
     * Interstellar before a cartoon seen in an older search).
     */
    private static List<Hit> localHits(Context c, String text) {
        List<Title> all = Catalog.get(c).known();
        synchronized (DETAILS) { all.addAll(DETAILS.values()); }
        List<Title> found = new ArrayList<>();
        final java.util.Map<Title, Integer> scores = new java.util.IdentityHashMap<>();
        for (Title t : all) {
            int s = Fuzzy.score(text, t.title);
            if (s <= 0) continue;
            found.add(t);
            scores.put(t, s);
        }
        Collections.sort(found, (a, b) -> {
            int sa = scores.get(a), sb = scores.get(b);
            return sa != sb ? sb - sa : Double.compare(b.rating, a.rating);
        });
        List<Hit> out = new ArrayList<>();
        for (Title t : found) {
            Title m = t.copy();
            Tmdb.refreshInstalled(c, m);
            m.stremio = !m.imdbId.isEmpty() && Services.stremioInstalled(c);
            out.add(new Hit(m, scores.get(t), Hit.LOCAL, out.size()));
        }
        return out;
    }

    /**
     * The /search/multi answer: cached by query, else one request (cancellable, 4 s connect, 6 s read). One quick retry
     * when the connection failed (not when TMDB answered with an error), and only while the query is live and no other
     * source has given a title yet. The retry gets what is left of TMDB_CAP_MS, so both tries end within 5 s.
     */
    private static JSONObject multi(Run run, String text) throws Exception {
        String cached;
        synchronized (MULTI) { cached = MULTI.get(text); }
        if (cached != null) return new JSONObject(cached);
        String path = "/search/multi?query=" + URLEncoder.encode(text, "UTF-8") + "&language=" + Tmdb.LANG
                + "&region=" + Tmdb.REGION + "&include_adult=false&page=1";
        JSONObject resp;
        long start = System.currentTimeMillis();
        try {
            resp = Tmdb.get(path, run.cancel);
        } catch (Net.HttpError e) {
            throw e;
        } catch (IOException e) {
            long left = TMDB_CAP_MS - (System.currentTimeMillis() - start);
            Net.Cancel again;
            synchronized (run) {
                if (run.done || run.cancel.isCancelled() || run.hasTitles() || left < RETRY_MIN_MS) throw e;
                again = run.retry = new Net.Cancel(RETRY_CONNECT_MS, (int) left);
            }
            resp = Tmdb.get(path, again);
        }
        synchronized (MULTI) { MULTI.put(text, resp.toString()); }
        return resp;
    }

    /** TMDB's matches as hits: movies and shows with a picture, in TMDB's order within a score band, at most 10. */
    private static List<Hit> tmdbHits(String text, JSONObject resp) throws Exception {
        JSONArray found = resp.getJSONArray("results");
        List<Hit> out = new ArrayList<>();
        for (int i = 0; i < found.length(); i++) {
            JSONObject o = found.getJSONObject(i);
            String type = o.optString("media_type");
            if (!type.equals("movie") && !type.equals("tv")) continue;
            Title t = Tmdb.summary(o, type);
            if (t.tmdbId == 0 || t.title.isEmpty() || t.backdropPath.isEmpty() && t.posterPath.isEmpty()) continue;
            out.add(new Hit(t, Fuzzy.score(text, t.title, o.optString(type.equals("movie") ? "original_title" : "original_name")),
                    Hit.TMDB, i));
        }
        Collections.sort(out, BEST);
        return out.size() > MAX_TITLES ? new ArrayList<>(out.subList(0, MAX_TITLES)) : out;
    }

    /**
     * Cinemeta's search for movies or shows (no key): name, year, IMDb id, poster, background (or the poster), IMDb rating,
     * genres and description. The address takes the words with %20 (not "+"). Throws when it can't answer.
     */
    private static List<Hit> cinemeta(Context c, String text, boolean movie, Net.Cancel cancel) throws Exception {
        String url = Catalog.CINEMETA + (movie ? "movie" : "series") + "/top/search="
                + URLEncoder.encode(text, "UTF-8").replace("+", "%20") + ".json";
        JSONArray metas = new JSONObject(Net.get(url, "Cinemeta", cancel)).getJSONArray("metas");
        boolean stremio = Services.stremioInstalled(c);
        List<Hit> out = new ArrayList<>();
        for (int i = 0; i < metas.length(); i++) {
            JSONObject m = metas.optJSONObject(i);
            if (m == null) continue;
            String imdb = m.optString("imdb_id", m.optString("id"));
            String name = m.optString("name");
            if (!imdb.startsWith("tt") || name.isEmpty()) continue;
            Title t = new Title();
            t.kind = movie ? "movie" : "tv";
            t.imdbId = imdb;
            t.title = name;
            String year = m.optString("releaseInfo");
            t.year = Tmdb.year(year.isEmpty() ? m.optString("year") : year);
            t.overview = m.optString("description");
            t.posterPath = m.optString("poster");
            t.backdropPath = m.optString("background");
            if (t.backdropPath.isEmpty()) t.backdropPath = t.posterPath;
            double rating = Catalog.parseDouble(m.optString("imdbRating"));
            if (rating > 0) {
                t.rating = rating;
                t.imdbRating = true;
            }
            JSONArray genres = m.optJSONArray("genres");
            for (int g = 0; genres != null && g < genres.length() && t.genres.size() < 2; g++) t.genres.add(genres.optString(g));
            t.stremio = stremio;
            out.add(new Hit(t, Fuzzy.score(text, name), Hit.CINEMETA, i * 2 + (movie ? 0 : 1)));
        }
        return out;
    }

    /**
     * A Cinemeta title's TMDB summary, found by its IMDb id (/find). Null when TMDB has no such title. Where TMDB has no
     * picture, the Cinemeta one stays.
     */
    private static Title resolve(Title t, Net.Cancel cancel) throws Exception {
        JSONObject r = Tmdb.get("/find/" + t.imdbId + "?external_source=imdb_id&language=" + Tmdb.LANG, cancel);
        JSONArray list = r.optJSONArray(t.isMovie() ? "movie_results" : "tv_results");
        if (list == null || list.length() == 0) return null;
        Title s = Tmdb.summary(list.getJSONObject(0), t.kind);
        if (s.tmdbId == 0) return null;
        s.imdbId = t.imdbId;
        s.stremio = t.stremio;
        if (s.backdropPath.isEmpty()) s.backdropPath = t.backdropPath;
        if (s.posterPath.isEmpty()) s.posterPath = t.posterPath;
        return s;
    }

    /** What makes two titles the same: their IMDb id, their TMDB id, or their kind, name and year. */
    private static List<String> keys(Title t) {
        List<String> k = new ArrayList<>();
        if (!t.imdbId.isEmpty()) k.add("imdb:" + t.imdbId);
        if (t.tmdbId != 0) k.add("tmdb:" + t.key());
        if (t.year > 0) k.add("name:" + t.kind + ":" + Fuzzy.norm(t.title) + ":" + t.year);
        return k;
    }

    /**
     * One title with its ways to watch (append_to_response=watch/providers,external_ids), from the details cache when
     * it is there. Installed flags and Stremio are read again every time: an app may have been installed since.
     */
    private static Title detail(Context c, Title t, Net.Cancel cancel) throws Exception {
        Title hit;
        synchronized (DETAILS) { hit = DETAILS.get(t.key()); }
        Title n;
        if (hit != null) {
            n = hit.copy();
            Tmdb.refreshInstalled(c, n);
        } else {
            JSONObject o = Tmdb.get("/" + t.kind + "/" + t.tmdbId + "?language=" + Tmdb.LANG
                    + "&append_to_response=watch/providers,external_ids", cancel);
            n = t.copy();
            Tmdb.details(c, n, o);
            synchronized (DETAILS) { DETAILS.put(t.key(), n.copy()); }
        }
        n.stremio = !n.imdbId.isEmpty() && Services.stremioInstalled(c);
        return n;
    }

    /** Scores within 300 of each other count as the same band (so the source and its order break the tie). */
    private static int band(int score) {
        return score / 300;
    }

    // MARK: - Apps

    private static final Object APPS = new Object();
    private static volatile boolean appsStale = true;
    private static List<String[]> launchable;

    /** Reads the installed apps on POOL (on open), so the first letters typed answer from the list in memory. */
    static void warm(Context c) {
        final Context app = c.getApplicationContext();
        POOL.execute(() -> {
            try {
                installedApps(app);
            } catch (Throwable e) {
                AppLog.w("search: apps: " + e);
            }
        });
    }

    /** The package list changed: the next search (or warm) reads it again. Any thread. */
    static void forgetApps() {
        appsStale = true;
    }

    /**
     * Installed apps whose name matches (case and accent insensitive, word prefix or substring, one typo from 4 letters).
     * Reads the package list only when it is stale: call it off the main thread.
     */
    static List<AppMatch> apps(Context c, String q) {
        List<AppMatch> out = new ArrayList<>();
        if (q == null || Fuzzy.norm(q).isEmpty()) return out;
        List<String[]> all = installedApps(c);
        List<int[]> scored = new ArrayList<>();
        for (int i = 0; i < all.size(); i++) {
            int s = Fuzzy.score(q, all.get(i)[1]);
            if (s > 0) scored.add(new int[] {i, s});
        }
        Collections.sort(scored, (a, b) -> b[1] != a[1] ? b[1] - a[1] : a[0] - b[0]);
        for (int[] s : scored) out.add(new AppMatch(all.get(s[0])[0], all.get(s[0])[1]));
        return out;
    }

    private static List<String[]> installedApps(Context c) {
        synchronized (APPS) {
            if (launchable == null || appsStale) {
                appsStale = false;   // cleared before the scan: a package change during it leaves it stale
                List<String[]> list = new ArrayList<>();
                for (String[] a : HomeApps.launchable(c)) {
                    if (a[0].equals(c.getPackageName()) || HomeApps.HIDDEN.contains(a[0])) continue;
                    list.add(a);
                }
                launchable = list;
            }
            return launchable;
        }
    }
}
