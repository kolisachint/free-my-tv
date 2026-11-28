package io.freemytv;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.SystemClock;
import android.text.TextPaint;

import java.util.ArrayList;
import java.util.List;

/**
 * The hero: the focused card's backdrop (w1280) anchored top-right in 1240 x 620, fading into the page on the left and bottom,
 * then the eyebrow kicker, the giant title (112 px, smaller when long), the gold IMDb chip + genre chips, the meta
 * line and the action pills (primary purple "Play on {best installed app}", the other installed apps, Stremio last,
 * a round "+" that adds the title to the Watchlist). A change crossfades both slides (alpha only, 150 ms). The
 * picture is asked for ~250 ms after the focus settles, so scrolling fast along a row loads nothing in between.
 * Geometry is the mock's (mock.css: eyebrow 190, title 238, chips 374, meta 444, actions 514).
 */
final class HomeHero {
    private static final long FADE_MS = 150, DEBOUNCE_MS = 250;
    private static final Object TAG = new Object();
    static final float X = 0, W = 1920, H = 620;
    /** The picture's box: top and right edges flush, the title column (x < 680) on the plain page. */
    static final float IMG_X = 680;
    /** At most 2 installed pills (STEP 0: 2 + Stremio + the + button fit the 980 px hero, 3 don't). */
    private static final int MAX_PILLS = 2;
    private static final float ACTIONS_Y = 514, ACTIONS_H = 72, PILL_GAP = 18;
    private static final float CHIPS_Y = 374, CHIPS_H = 48;
    private static final int GOLD = 0xFFF5C518, PURPLE = 0xFF7C5CFF;

    /** One action pill (a provider, Stremio, the card's own app, or the + that adds the title to the Watchlist). */
    static class Pill {
        String label = "", talk = "", initial = "";
        Title.Provider provider;   // the app it opens (null: Stremio, the card itself, or the +)
        boolean primary, stremio, plus, app;
        boolean saved;   // the +: the title is already on the Watchlist (drawn as a check)
        final RectF rect = new RectF();
    }

    private static final class Chip {
        String head = "", text = "";   // "IMDb" + "7.8", or a genre
        float w;
    }

    static final class Slide {
        String key = "", title = "", eyebrow = "";
        String[] metaParts = new String[0];
        String url = "";
        TextPaint titlePaint;
        final List<Chip> chips = new ArrayList<>();
        final List<Pill> pills = new ArrayList<>();
        Title titleObj;          // the focused title (null on a Continue card without a rows match)
        Title match;             // rows.match(cont), when the title is only known to Continue
        ContinueItem cont;
        Bitmap img;
        long imgAt;
    }

    private final HomeView home;
    private final Fx fx;
    private Slide cur = new Slide(), old;
    private long fadeAt;
    private final Runnable load = this::loadNow;
    private int imgW = 1240, imgH = 620;

    HomeHero(HomeView home, Fx fx) {
        this.home = home;
        this.fx = fx;
    }

    void size(float k) {
        imgW = Math.round((W - IMG_X) * k);
        imgH = Math.round(H * k);
    }

    /** Shows the card the focus is on (`row` is its HomeRows row, for the eyebrow); `match` is its full data when we have it. */
    void show(HomeRows.Card card, Title match, int row) {
        if (card == null) return;
        String key = card.key();
        if (key.equals(cur.key)) return;
        Slide s = new Slide();
        s.key = key;
        s.cont = card.cont;
        s.match = match;
        Title t = card.title != null ? card.title : match;
        s.titleObj = t;
        if (t != null) {
            s.title = t.title;
            s.titlePaint = t.title.length() > 26 ? fx.heroTitleX : t.title.length() > 16 ? fx.heroTitleL : fx.heroTitle;
            // Too wide at that size: one size down before cutting it with an ellipsis.
            if (s.titlePaint != fx.heroTitleX && s.titlePaint.measureText(s.title) > 900) {
                s.titlePaint = s.titlePaint == fx.heroTitle ? fx.heroTitleL : fx.heroTitleX;
            }
            s.title = Fx.fit(s.title, s.titlePaint, 900);
            boolean resume = card.cont != null && ContinueItem.SOURCE_STREMIO.equals(card.cont.source);
            s.eyebrow = (resume ? Ui.tr("Continue in Stremio") : eyebrowFor(t, row)).toUpperCase(Ui.locale());
            s.metaParts = fitMeta(metaParts(t, resume ? card.cont.subtitle : ""));
            if (t.rating > 0) {
                Chip imdb = new Chip();
                imdb.head = "IMDb";
                imdb.text = t.ratingText();
                s.chips.add(imdb);
            }
            for (String g : t.genres) {
                if (g.isEmpty() || s.chips.size() >= 3) continue;
                Chip c = new Chip();
                c.text = Fx.fit(g, fx.heroChip, 300);
                s.chips.add(c);
            }
            for (Chip c : s.chips) c.w = chipW(c);
            boolean history = card.cont != null && !ContinueItem.SOURCE_STREMIO.equals(card.cont.source);
            if (card.cont != null && !history) {
                addPill(s, Ui.trf("Resume on {app}", "app", "Stremio"), null, true, true, false);
            } else if (history) {
                Pill p = addPill(s, Ui.trf("Watch in {app}", "app", card.cont.sourceName), null, true, false, false);
                p.app = true;
            } else {
                List<Title.Provider> inst = new ArrayList<>();
                for (Title.Provider p : t.providers) {
                    if (!p.installed || "Stremio".equals(p.name)) continue;
                    boolean seen = false;
                    for (Title.Provider q : inst) if (q.name.equals(p.name)) { seen = true; break; }
                    if (!seen) inst.add(p);
                    if (inst.size() >= MAX_PILLS) break;
                }
                for (int i = 0; i < inst.size(); i++) {
                    Title.Provider p = inst.get(i);
                    addPill(s, i == 0 ? Ui.trf("Play on {app}", "app", p.name) : p.name, p, i == 0, false, false);
                }
                if (t.stremio) addPill(s, "Stremio", null, inst.isEmpty(), true, false);
            }
            s.url = t.backdropUrl(1280);
        } else {
            // A Continue card with no match in the rows: the title and its subtitle, Stremio to resume, + to save.
            ContinueItem ci = card.cont;
            s.title = ci != null ? ci.title : card.name;
            s.titlePaint = fx.heroTitle;
            s.title = Fx.fit(s.title, s.titlePaint, 900);
            s.eyebrow = Ui.tr("Continue in Stremio").toUpperCase(Ui.locale());
            if (ci != null) {
                s.metaParts = new String[] {Fx.fit(ci.subtitle, fx.heroMeta, 940)};
                if (ContinueItem.SOURCE_STREMIO.equals(ci.source)) {
                    addPill(s, Ui.trf("Resume on {app}", "app", "Stremio"), null, true, true, false);
                } else {
                    Pill p = addPill(s, Ui.trf("Watch in {app}", "app", ci.sourceName), null, true, false, false);
                    p.app = true;
                }
                s.url = ci.backdropUrl(1280);
            }
        }
        Title plus = plusTitle(s);
        String plusKey = Watchlist.keyFor(plus);
        if (plusKey != null) {
            Pill p = addPill(s, "+", null, false, false, true);
            p.saved = Watchlist.get(home.context()).has(plusKey);   // already saved: a check, not a +
            p.talk = p.saved ? Ui.tr("In your Watchlist") : Ui.tr("Add to Watchlist");
        }
        layoutPills(s);
        swap(s);
    }

    /** The kicker above the title: where the title comes from, or what it earned. */
    private static String eyebrowFor(Title t, int row) {
        if (row == HomeRows.WATCH) return Ui.tr("In your Watchlist");
        if (t.rating >= 8) return Ui.tr("Critics pick");
        if (t.year == HomeRows.THIS_YEAR) return t.isMovie() ? Ui.tr("New release") : Ui.tr("New this year");
        return t.isMovie() ? Ui.tr("Popular movie") : Ui.tr("Popular show");
    }

    /** "2026 · 1h 49m · Actor One, Actor Two" (no genres: those are the chips). */
    /** "2010 · 1h 50m · Jeff Bridges, Hailee Steinfeld"; a Stremio spot ("S2 E5 · 23 min left") takes the cast's place. */
    private static String[] metaParts(Title t, String spot) {
        List<String> parts = new ArrayList<>();
        if (t.year > 0) parts.add(String.valueOf(t.year));
        if (t.isMovie() && t.runtime > 0) {
            parts.add(t.runtime >= 60 ? (t.runtime / 60) + "h " + (t.runtime % 60) + "m" : t.runtime + "m");
        } else if (!t.isMovie() && t.seasons > 0) {
            parts.add(Ui.plural("plural|one:{n} season|other:{n} seasons", t.seasons));
        }
        if (!spot.isEmpty()) {
            parts.add(spot);
        } else if (!t.cast.isEmpty()) {
            String head = t.cast.get(0);
            if (t.cast.size() > 1) head += ", " + t.cast.get(1);
            parts.add(head);
        }
        return parts.toArray(new String[0]);
    }

    /** Meta parts ellipsized left to right (setup only: fit allocates, never per frame). */
    private String[] fitMeta(String[] parts) {
        String[] out = new String[parts.length];
        float used = 0;
        for (int i = 0; i < parts.length; i++) {
            out[i] = Fx.fit(parts[i], fx.heroMeta, Math.max(40, 940 - used));
            used += fx.heroMeta.measureText(out[i]) + 14;
        }
        return out;
    }

    /**
     * The title the + would save (null: nothing sane to save, so the + stays hidden). A rows match beats the
     * Continue card's bare copy; a Stremio card without an IMDb id has no key and can't join the row.
     */
    static Title plusTitle(Slide s) {
        if (s.titleObj != null) return s.titleObj;
        if (s.match != null) return s.match;
        if (s.cont == null) return null;
        Title c = new Title();
        c.tmdbId = s.cont.tmdbId;
        c.kind = s.cont.kind;
        c.title = s.cont.title;
        c.imdbId = s.cont.imdbId;
        return c;
    }

    private Pill addPill(Slide s, String label, Title.Provider provider, boolean primary, boolean stremio, boolean plus) {
        Pill p = new Pill();
        p.label = plus ? "+" : Fx.fit(label, fx.actBtn, primary ? 420 : 260);
        if (!plus) p.initial = p.label.isEmpty() ? "" : p.label.substring(0, 1).toUpperCase(Ui.locale());
        p.talk = p.label;
        p.provider = provider;
        p.primary = primary;
        p.stremio = stremio;
        p.plus = plus;
        s.pills.add(p);
        return p;
    }

    /** The pill rects (design px): the primary, the other apps, Stremio last, then the round +. */
    private void layoutPills(Slide s) {
        float x = 96;
        for (Pill p : s.pills) {
            float w = p.plus ? ACTIONS_H : fx.actBtn.measureText(p.label) + 108;
            p.rect.set(x, ACTIONS_Y, x + w, ACTIONS_Y + ACTIONS_H);
            x += w + PILL_GAP;
        }
    }

    private float chipW(Chip c) {
        if (!c.head.isEmpty()) return fx.chipSmall.measureText(c.head) + 6 + fx.heroChip.measureText(c.text) + 40;
        return fx.heroChip.measureText(c.text) + 40;
    }

    private void swap(Slide s) {
        old = cur;
        cur = s;
        fadeAt = SystemClock.uptimeMillis();
        home.handler().removeCallbacks(load);
        Images.cancel(TAG);
        if (!s.url.isEmpty()) {
            Bitmap hit = Images.peek(s.url, imgW, imgH);
            if (hit != null) {
                s.img = hit;
                s.imgAt = fadeAt - FADE_MS;
            } else {
                home.handler().postDelayed(load, DEBOUNCE_MS);
            }
        }
        home.wake();
    }

    private void loadNow() {
        final Slide s = cur;
        final String url = s.url;
        if (url.isEmpty() || s.img != null) return;
        Images.get(url, imgW, imgH, TAG, (u, b) -> {
            if (b == null || s != cur) return;
            s.img = b;
            s.imgAt = SystemClock.uptimeMillis();
            home.wake();
        });
    }

    /** Frees the pictures (home paused or memory low); the next show() asks again. */
    void drop() {
        home.handler().removeCallbacks(load);
        Images.cancel(TAG);
        cur.img = null;
        old = null;
        cur.key = "";
    }

    int loaded() { return (cur.img != null ? 1 : 0) + (old != null && old.img != null ? 1 : 0); }

    /** True while a fade runs (the home keeps drawing). */
    boolean moving(long now) {
        boolean m = now - fadeAt < FADE_MS || (cur.img != null && now - cur.imgAt < FADE_MS);
        if (!m && old != null) old = null;
        return m;
    }

    /** The slide on screen: its pills, title and Continue card drive the hero actions. */
    Slide slide() { return cur; }

    int pillCount() { return cur.pills.size(); }

    void pillRect(int i, RectF out) {
        if (i < 0 || i >= cur.pills.size()) return;
        out.set(cur.pills.get(i).rect);
    }

    void draw(Canvas c, float alpha, int act, Spring[] actF) {
        long now = SystemClock.uptimeMillis();
        float t = ease((now - fadeAt) / (float) FADE_MS);
        if (old != null && t >= 1) old = null;
        if (old != null) image(c, old, (1 - t) * alpha, now);
        image(c, cur, (old == null ? 1 : t) * alpha, now);
        // The page colors over the picture's left (text legibility) and bottom edges.
        boolean night = fx.night > 0.001f;
        float a = Math.min(1, alpha > 0.999f ? 1 : alpha);
        fx.bitmap.setAlpha(Math.round(255 * (1 - fx.night) * a));
        fx.rect2.set(IMG_X, 0, X + W, H);
        if (fx.night < 0.999f) c.drawBitmap(fx.heroFade(false), null, fx.rect2, fx.bitmap);
        if (night) {
            fx.bitmap.setAlpha(Math.round(255 * fx.night * a));
            c.drawBitmap(fx.heroFade(true), null, fx.rect2, fx.bitmap);
        }
        if (old != null) text(c, old, (1 - t) * alpha, -1, null);
        text(c, cur, (old == null ? 1 : t) * alpha, act, actF);
    }

    private void image(Canvas c, Slide s, float a, long now) {
        if (s.img == null || a <= 0.004f) return;
        float f = ease((now - s.imgAt) / (float) FADE_MS);
        fx.coverImageTopRight(c, s.img, IMG_X, 0, X + W, H, Math.round(255 * a * f));
    }

    private void text(Canvas c, Slide s, float a, int act, Spring[] actF) {
        if (a <= 0.004f || s.title.isEmpty()) return;
        // Eyebrow: a lavender dot and the kicker, uppercase.
        fx.eyebrow.setColor(Fx.alpha(fx.tone(0xFF5B4BD6, 0xFFA48BFF), a));
        float eBase = Fx.base(190, 30, fx.eyebrow);
        c.drawText(s.eyebrow, 116, eBase, fx.eyebrow);
        fx.fill.setColor(Fx.alpha(fx.tone(0xFF5B4BD6, 0xFFA48BFF), a));
        c.drawCircle(100, eBase - 8, 4, fx.fill);
        TextPaint tp = s.titlePaint != null ? s.titlePaint : fx.heroTitle;
        tp.setColor(Fx.alpha(fx.ink(), a));
        c.drawText(s.title, 96, Fx.base(238, 106, tp), tp);
        float x = 96;
        for (Chip chip : s.chips) {
            boolean imdb = !chip.head.isEmpty();
            fx.fill.setColor(imdb ? Fx.alpha(GOLD, a)
                    : Fx.alpha(fx.tone(0xFFE8E8EC, 0x24FFFFFF), a));
            fx.rect.set(x, CHIPS_Y, x + chip.w, CHIPS_Y + CHIPS_H);
            c.drawRoundRect(fx.rect, 24, 24, fx.fill);
            if (!imdb) {
                fx.stroke.setColor(Fx.alpha(fx.tone(0xFFD8D8DC, 0x3DFFFFFF), a));
                fx.stroke.setStrokeWidth(2);
                fx.rect.inset(1, 1);
                c.drawRoundRect(fx.rect, 23, 23, fx.stroke);
            }
            if (imdb) {
                fx.chipSmall.setColor(Fx.alpha(0xFF111111, a));
                c.drawText(chip.head, x + 20, Fx.base(CHIPS_Y, CHIPS_H, fx.chipSmall), fx.chipSmall);
                fx.heroChip.setColor(Fx.alpha(0xFF111111, a));
                c.drawText(chip.text, x + 20 + fx.chipSmall.measureText(chip.head) + 6,
                        Fx.base(CHIPS_Y, CHIPS_H, fx.heroChip), fx.heroChip);
            } else {
                fx.heroChip.setColor(Fx.alpha(fx.ink(), a));
                c.drawText(chip.text, x + 20, Fx.base(CHIPS_Y, CHIPS_H, fx.heroChip), fx.heroChip);
            }
            x += chip.w + 12;
        }
        // Meta: "2026 · 1h 49m · Name One, Name Two", dots between.
        fx.heroMeta.setColor(Fx.alpha(fx.tone(0xFF3A3A3F, 0xFFD8D8DC), a));
        x = 96;
        float mBase = Fx.base(444, 32, fx.heroMeta);
        for (int i = 0; i < s.metaParts.length; i++) {
            if (i > 0) {
                fx.fill.setColor(Fx.alpha(fx.tone(0xFF8E8E93, 0xFFB8B8BE), a));
                c.drawCircle(x + 7, mBase - 8, 2, fx.fill);
                x += 14;
            }
            c.drawText(s.metaParts[i], x, mBase, fx.heroMeta);
            x += fx.heroMeta.measureText(s.metaParts[i]);
        }
        for (int i = 0; i < s.pills.size(); i++) {
            Pill p = s.pills.get(i);
            float f = act == i && actF != null && i < actF.length ? Ui.clamp(actF[i].value) : 0;
            pill(c, p, f, a);
        }
    }

    /** One action pill: purple Play first, glass for the others, a round + last; focused goes white. */
    private void pill(Canvas c, Pill p, float f, float a) {
        RectF r = p.rect;
        float cx = r.centerX(), cy = r.centerY(), s = 1 + 0.06f * f;
        c.save();
        c.translate(cx, cy);
        c.scale(s, s);
        c.translate(-cx, -cy);
        if (f > 0.01f) {
            fx.fill.setColor(Fx.alpha(0xFFFFFFFF, a));
        } else if (p.primary) {
            fx.fill.setColor(Fx.alpha(PURPLE, a));
        } else {
            fx.fill.setColor(Fx.alpha(fx.tone(0xFFE8E8EC, 0x24FFFFFF), a));
        }
        fx.rect.set(r);
        c.drawRoundRect(fx.rect, 36, 36, fx.fill);
        if (f <= 0.01f && !p.primary) {
            fx.stroke.setColor(Fx.alpha(fx.tone(0xFFD8D8DC, 0x3DFFFFFF), a));
            fx.stroke.setStrokeWidth(2);
            fx.rect.inset(1, 1);
            c.drawRoundRect(fx.rect, 35, 35, fx.stroke);
        }
        int ink = f > 0.01f ? Fx.alpha(Fx.INK, a)
                : p.primary ? Fx.alpha(0xFFFFFFFF, a) : Fx.alpha(fx.ink(), a);
        if (p.plus) {
            // The + that adds the title to the Watchlist: drawn, never a font glyph.
            fx.stroke.setColor(ink);
            fx.stroke.setStrokeWidth(5);
            fx.stroke.setStrokeCap(Paint.Cap.ROUND);
            if (p.saved) {
                c.drawLine(cx - 13, cy + 1, cx - 4, cy + 10, fx.stroke);
                c.drawLine(cx - 4, cy + 10, cx + 13, cy - 9, fx.stroke);
            } else {
                c.drawLine(cx - 12, cy, cx + 12, cy, fx.stroke);
                c.drawLine(cx, cy - 12, cx, cy + 12, fx.stroke);
            }
            fx.stroke.setStrokeCap(Paint.Cap.BUTT);
        } else {
            if (p.stremio) {
                fx.fill.setColor(Fx.alpha(f > 0.01f ? PURPLE : 0xFF7B5BF5, a));
                fx.rect.set(r.left + 26, cy - 17, r.left + 60, cy + 17);
                c.drawRoundRect(fx.rect, 9, 9, fx.fill);
                float sw = fx.actBtn.measureText("S");
                fx.actBtn.setColor(Fx.alpha(0xFFFFFFFF, a));
                c.drawText("S", r.left + 43 - sw / 2, Fx.base(cy - 17, 34, fx.actBtn), fx.actBtn);
            } else if (p.primary) {
                fx.fill.setColor(Fx.alpha(0x38FFFFFF, a));
                fx.rect.set(r.left + 26, cy - 17, r.left + 60, cy + 17);
                c.drawRoundRect(fx.rect, 9, 9, fx.fill);
                Symbols.draw(home.context(), c, "play", r.left + 43, cy + 1, 26, ink);
            } else {
                fx.fill.setColor(Fx.alpha(fx.tone(0x1F000000, 0x38FFFFFF), a));
                fx.rect.set(r.left + 26, cy - 17, r.left + 60, cy + 17);
                c.drawRoundRect(fx.rect, 9, 9, fx.fill);
                float iw = fx.actBtn.measureText(p.initial);
                fx.actBtn.setColor(ink);
                c.drawText(p.initial, r.left + 43 - iw / 2, Fx.base(cy - 17, 34, fx.actBtn), fx.actBtn);
            }
            fx.actBtn.setColor(ink);
            c.drawText(p.label, r.left + 26 + 34 + 14, Fx.base(ACTIONS_Y, ACTIONS_H, fx.actBtn), fx.actBtn);
        }
        if (f > 0.01f) fx.ring(c, r.left, r.top, r.right, r.bottom, 36, f);
        c.restore();
    }

    static float ease(float t) {
        t = Ui.clamp(t);
        return t * t * (3 - 2 * t);
    }
}
