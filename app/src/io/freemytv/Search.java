package io.freemytv;

import android.content.Context;
import android.os.Process;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Search: TMDB's /search/multi (movies and shows, en-US, your region, no adult titles) plus the apps on the TV whose
 * name matches. The caller debounces (~250 ms after the last key) or searches at once (Enter).
 *
 * Text first: the titles go out as summaries the moment /search/multi answers; then each one's ways to watch arrives
 * in parallel and is merged into the same list, one answer per arrival (the last one is final, partial false). The
 * work runs on POOL, its own 3 threads (never Work.io, so the home's rows and recs can't starve it); nothing on POOL
 * waits for another POOL job. A query has one deadline (DEADLINE_MS, on the main thread): when it passes, what is
 * there is answered as final and the requests in flight are cut. A newer query() or cancel() cuts the one running.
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
        boolean failed;                             // the network or TMDB failed (titles is empty then)
    }

    interface Callback { void onResult(Result result); }

    private static final int MAX_TITLES = 10, MULTI_CACHE = 20, DETAIL_CACHE = 60;
    /** Tighter than the home's 8 s / 15 s: a slow TMDB shows "No connection" sooner. */
    private static final int CONNECT_MS = 4000, READ_MS = 6000;
    /** A whole query, from the keys to the final answer. */
    private static final long DEADLINE_MS = 15_000L;
    private static final int MIN_NOW = 2, MIN_TYPED = 3;

    /** Search's own 3 daemon threads at the default priority (not background). */
    private static final ThreadPoolExecutor POOL = new ThreadPoolExecutor(3, 3, 20, TimeUnit.SECONDS,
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

    /** One query: its state changes under its own lock (POOL threads and the deadline on the main thread meet here). */
    private static final class Run {
        final Context app;
        final String text;
        final Callback cb;
        final Net.Cancel cancel = new Net.Cancel(CONNECT_MS, READ_MS, true);   // direct: IPv4 first (see Net.getDirect)
        final Runnable deadline = this::expire;
        List<AppMatch> apps = new ArrayList<>();
        List<Title> top;            // null until /search/multi answered
        int left;                   // details still to come
        boolean failed, done;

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
            Result r = new Result();
            r.query = text;
            r.apps = new ArrayList<>(apps);
            r.titles = top == null ? new ArrayList<>() : new ArrayList<>(top);
            r.partial = !last;
            r.failed = failed;
            Work.MAIN.post(() -> { if (running == this) cb.onResult(r); });
        }

        /** The deadline (main thread): the requests are cut, and what is there is the answer. */
        void expire() {
            synchronized (this) {
                if (done) return;
                cancel.cancel();
                failed = top == null;
                give(true);
            }
        }
    }

    /**
     * Runs the search on POOL and calls `cb` on the main thread with the answers, unless a newer query() or cancel()
     * came first (then never). `now` (Enter, voice, the chips) searches from 2 letters; typing waits for 3. Shorter
     * queries, or no TMDB key, answer at once with the app matches only.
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
        old.cancel.cancel();
    }

    /** POOL: the apps, then /search/multi, then the details (each on its own POOL job). */
    private static void search(Run run, boolean now) {
        try {
            List<AppMatch> apps = apps(run.app, run.text);
            synchronized (run) {
                run.apps = apps;
                if (run.text.length() < (now ? MIN_NOW : MIN_TYPED) || !Tmdb.hasKey()) {
                    run.failed = !Tmdb.hasKey() && run.text.length() >= MIN_TYPED;
                    run.give(true);
                    return;
                }
            }
            List<Title> top = rank(run.text, multi(run.text, run.cancel));
            synchronized (run) {
                run.top = top;
                run.left = top.size();
                run.give(top.isEmpty());   // text first: the summaries are on screen now
            }
            for (int i = 0; i < top.size(); i++) {
                final int slot = i;
                final Title summary = top.get(i);
                POOL.execute(() -> detailed(run, slot, summary));
            }
        } catch (Exception e) {
            if (run.cancel.isCancelled()) return;
            AppLog.w("search '" + run.text.length() + " letters' failed: " + e);
            synchronized (run) {
                run.failed = true;
                run.give(true);
            }
        }
    }

    /** POOL: one title's ways to watch, then its slot in the list and a new answer (the last one is final). */
    private static void detailed(Run run, int slot, Title summary) {
        Title d = null;
        try {
            if (!run.cancel.isCancelled()) d = detail(run.app, summary, run.cancel);
        } catch (Exception e) {
            if (!run.cancel.isCancelled()) AppLog.w("search: details " + summary.tmdbId + ": " + e.getMessage());
        }
        if (d != null) Catalog.get(run.app).remember(d);
        synchronized (run) {
            if (run.done) return;
            if (d != null) run.top.set(slot, d);
            run.left--;
            run.give(run.left == 0);
        }
    }

    /**
     * The /search/multi answer: cached by query, else one request (cancellable, 4 s connect, 6 s read). One retry when
     * the connection failed (not when TMDB answered with an error).
     */
    private static JSONObject multi(String text, Net.Cancel cancel) throws Exception {
        String cached;
        synchronized (MULTI) { cached = MULTI.get(text); }
        if (cached != null) return new JSONObject(cached);
        String path = "/search/multi?query=" + URLEncoder.encode(text, "UTF-8") + "&language=" + Tmdb.LANG
                + "&region=" + Tmdb.REGION + "&include_adult=false&page=1";
        JSONObject resp;
        try {
            resp = Tmdb.get(path, cancel);
        } catch (Net.HttpError e) {
            throw e;
        } catch (IOException e) {
            if (cancel.isCancelled()) throw e;
            resp = Tmdb.get(path, cancel);
        }
        synchronized (MULTI) { MULTI.put(text, resp.toString()); }
        return resp;
    }

    /** The ranked summaries (best first, at most 10) from a /search/multi answer. */
    private static List<Title> rank(String text, JSONObject resp) throws Exception {
        JSONArray found = resp.getJSONArray("results");
        final List<Title> list = new ArrayList<>();
        final List<Integer> scores = new ArrayList<>();
        for (int i = 0; i < found.length(); i++) {
            JSONObject o = found.getJSONObject(i);
            String type = o.optString("media_type");
            if (!type.equals("movie") && !type.equals("tv")) continue;
            Title t = Tmdb.summary(o, type);
            if (t.tmdbId == 0 || t.title.isEmpty() || t.backdropPath.isEmpty() && t.posterPath.isEmpty()) continue;
            list.add(t);
            scores.add(Fuzzy.score(text, t.title, o.optString(type.equals("movie") ? "original_title" : "original_name")));
        }
        // Best first: titles that match the words, in TMDB's own (popularity) order within the same score band; the
        // rest (TMDB matched something we don't, like a translated name) after them.
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) order.add(i);
        Collections.sort(order, (a, b) -> {
            int sa = scores.get(a), sb = scores.get(b);
            if (sa > 0 != sb > 0) return sa > 0 ? -1 : 1;
            if (sa > 0 && sb > 0 && band(sa) != band(sb)) return band(sb) - band(sa);
            return a - b;   // stable: TMDB's order
        });
        final List<Title> top = new ArrayList<>();
        for (int i : order) if (top.size() < MAX_TITLES) top.add(list.get(i));
        return top;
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

    /** Scores within 300 of each other count as the same band (so popularity order breaks the tie). */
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
        forgetApps();
        POOL.execute(() -> installedApps(app));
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
