# Home screen mock

Static design mock of the redesigned TV home. 1920x1080 stage, scaled to the window. No real TV integration.

**Base look = the reference design** `free-my-tv-home.html` (dark Android-TV home): its tokens (`:root` vars), header
(Search pill + clock), hero (eyebrow, 112 px h1, IMDb/genre chips, meta line, Play/app pills + round "+"), rows
(`.row-head` + `.track` of 352x198 `.card`s, white focus ring, 1.08 scale), search overlay (blur) are copied as-is at the
top of `mock.css`. Only change: `#stage` is `left:0;top:0;transform-origin:0 0` and `fit()` translates + scales (the
reference's `left/top:50%` pushed the canvas off-screen). Everything below the "mock additions" banner is ours.
Data and behavior come from `data.js` (real Cinemeta titles/posters) and `search.js` (search engine, unchanged).

Rows: Continue in Stremio (2, progress + S2E5) → Watchlist (8; hold Enter 500 ms removes) → Movies 15 → Shows 15 →
Apps (installed only) → Shortcuts. Rows live in a clip under the hero; the focused row slides to its top, so it is
always on screen. Hero follows focus; actions: Play on best installed app, other installed apps, Stremio last, "+"
adds to Watchlist. Down from Shortcuts opens the drawer.

## Open

    open mock/index.html

or, from the repo root:

    python3 -m http.server      # then http://localhost:8000/mock/

Images load from the internet (metahub, Cinemeta). Offline, cards show a gradient with the title.

## Keys

| Key | Action |
|---|---|
| Arrows | Move focus |
| Enter | Open details (cards) / toast (everything else). On a Watchlist card, tapping Enter also shows a "Hold OK to remove" hint; holding Enter removes it |
| Backspace or Esc | Back (closes details, then drawer) |
| N | Day / night |
| O | Overview: whole home on one scrolling page, each part labelled "Component: ..." (O or Esc leaves) |
| H | Hide / show the key hint strip (bottom right) |
| Mouse wheel | Down / up one row (throttled); shift+wheel or sideways wheel = left / right |
| Hover / click / right-click | Hover focuses, click = Enter, right-click = Back |
| R | Low-RAM look: no shadows, blur, filters or Ken Burns on / off |
| D | Debug overlay (bottom-left, above the hint strip): images loaded, estimated decoded MB, last frame ms |
| W | Wi-Fi connected / disconnected |
| S or / | Search (letters type inside it; Backspace deletes, Back when empty) |
| M | Simulated remote mic (on home or in search): the field itself shows "Listening…" and the words as they come in, the mic chip turns into a dark "Listening…" pill, then the phrase becomes the query. Nothing moves. Back, M or Enter on the mic chip stops listening |

Down from the Shortcuts row opens the drawer. Up from its first row closes it. Up from the first page row wraps to the Shortcuts row.

## URL flags (for screenshots)

`?overview` `?night` `?drawer` `?offline` (Wi-Fi shows "No internet") `?nocontinue` (Continue row hidden, focus starts on Movies) `?norecent` (clears the saved launch history; the Continue row then shows only Stremio items)
`?search` `?search=spider` `?search=xyzq` `?mic` (open Search, with a query, with no results, or already listening) `?micerr` (the next listen hears nothing: after ~2 s the hint says "Didn't catch that…" and the field goes back to the old query)
`?search=ab` (1-2 letters: hint "Type 3 or more letters", Recent and Trending) `?voice=Mirzapur%20on%20TV` (opens Search with that transcript; " on TV" is stripped, so the box reads "Mirzapur")
`?lowram` (lighter variant of the default: no shadows at all; same as key R) `?debug` (debug overlay, same as key D)
 `?details=movie:2` `?details=show:3` `?details=cont:0` `?details=watch:0`
`?focus=movie:5` `?focus=apps:2` `?focus=short:2` `?focus=watch:2` (combine with `&`). `?nowatchlist` hides the Watchlist row (empty state).

## Components

1. **Stage**: fixed 1920x1080, scaled by transform.
2. **Page background**: near-black cinematic gradient; `?night` makes it even darker.
3. **Top bar**: Search pill top-left (magnifier + "Search", hover/Enter/click or S opens search, focusable; Down goes back to the rows), clock + short date top-right. Nothing else up here.
4. **Shortcuts row** (bottom of the page, after the Apps shelf): 4 slim dark cards (84 px tall, quieter than movie rows) — Search, Inputs (HDMI), Wi-Fi, Settings — same actions as the old top buttons, keyboard-focusable like any other row (arrows move, Enter activates). Wi-Fi draws 4 signal bars (3 lit) and the network name ("Home-5G"); disconnected = faint bars with a slash and the label "No internet" (`?offline`, key W toggles). There is no Live TV entry anywhere.
5. **Hero backdrop**: focused item's image, full-bleed edge-to-edge, 620 tall, masked to fade into the dark page on the left (text legibility) and bottom; crossfades. First row label sits at ~704, just below the hero's bottom edge.
6. **Hero text**: kicker eyebrow when earned ("CRITICS PICK", letterspaced lavender, rating ≥ 8; else "NEW" when the year is the current year), giant white title (1 line, ellipsis, 52 px), IMDb amber pill + first-genre rose pill, then a plain meta line (24 px: year · runtime · extra genres). No description line — visuals are prime. Text and backdrop update together in one fade. (Dropped: the year/runtime jewel pills — the meta line carries the facts now.)
7. **Hero actions**: first pill is the primary action (purple fill, white play glyph, "Play on {App}" — same installed-first app as before; click/Enter opens the title, behavior unchanged), the rest are glass secondary pills with check icons, Stremio last, then a round "+" that adds the title to the Watchlist (same add path as hold-OK, toast confirms). No "Watch on" label.
8. **Row label + position counter** ("3 / 15", only on the focused row).
9. **Component: Continue** (row "Continue", landscape cards, max 4): last 2 clicked titles + last 2 Stremio in-progress, newest first. Stremio cards show a progress bar + "Sx Ey · NNm left" label over the image bottom. Pressing Enter on a title card in Movies or Shows pushes that title to the front of the clicked part (in memory, this session). Launches from the details sheet (Watch or an installed way to watch, also from Search) are also recorded in `localStorage` key `mock.recent` as `{id, kind, title, app, at}`, newest first, de-duplicated by title, max 20, seeded on first load (a Netflix movie, a Prime show); they count as clicked titles too. A clicked card reopens the details sheet; a Stremio card toasts "Resuming in Stremio". Row hidden when empty or with `?nocontinue`.
9b. **Component: Watchlist** (row "Watchlist", landscape cards, 8 saved titles, mixed movies + shows): same cards, hero and details as Movies / Shows. Enter opens details (and toasts the hold hint once); holding Enter (key repeat) removes the card with a toast, in memory this session. Row hidden when empty (`?nowatchlist` forces the empty state).
10. **Media card** (landscape 360x203 stills, 15 movies, 15 shows): image, title, year · IMDb, purple "NEW" badge top-left when the year is the current year.
11. **Card fallback**: gradient + title when an image fails.
12. **Focus + surface treatment**: one corner radius (24 px), one shadow (`0 8px 24px rgba(10,10,15,0.28)`, dropped by `?lowram`), one focus ring (white 6 px outline via `ring()`) across hero pills, poster cards and Shortcuts cards.
13. **Row scroll**: vertical (translateY of rows) and horizontal (translateX of strip).
14. **App shelf**: glass platter with brand-color tiles, installed apps only (6: Netflix, YouTube, Prime Video, Apple TV, JioHotstar, Stremio). The Shortcuts row sits right below it.
15. **Drawer**: Inputs row (HDMI 1-4, one "No signal" dashed + dimmed) and Shortcuts row (Wi-Fi, Home Settings, TV Settings, All Apps). Down from the Shortcuts row opens it. Up from its first row closes it. Up from the first page row wraps to the Shortcuts row.
16. **Details sheet**: backdrop, poster, title, meta, overview, cast, two buttons.
17. **Ways to watch panel**: an INSTALLED group first, then a NOT INSTALLED group (dimmed), then ALSO with "via Stremio" last. Each row shows its kind (Stream / Rent / Buy) and price. Every row responds: installed = "Opens …" toast, not installed = "… is not installed on this TV" toast.
18. **Footnote**: "Where-to-watch data: JustWatch via TMDB".
19. **Toast**: bottom pill for every fake action.
20. **Debug overlay** (D): bottom-left stats panel (above the hint strip, clear of the clock).
20b. **Hint strip**: bottom-right key list (H hides).
21. **Overview mode**: the labelled all-in-one page.
22. **Day/night + low-RAM switches**.
23. **Component: Search** (`search.js`): full-screen sheet; query field (52 px) with caret + mic chip; on-screen TV keyboard (a-z, 0-9, Space, Delete, Clear) plus real typing. Title results need 3+ letters (letters only, spaces do not count); with 1-2 letters the hint "Type 3 or more letters" shows and apps may still match. The top 3 results show at once and the list fills to 10 after ~300 ms (simulated lazy load). Results are a vertical list ordered by best match (every result looks like the best-match card: backdrop, title, meta, 2-line overview, installed chips + Stremio; list scrolls, counter "2 / 9"; app matches are compact tiles at the end). The first result is preselected (dashed ring) as soon as results appear; Right or Down from the keyboard lands on it (solid ring). After a mic search focus lands on result 1; empty state "No results for ‘xyz’. Try a shorter word."; before typing: Recent searches (localStorage `fmtv_recent`, max 5) and Trending chips.
23b. **Voice** (M): in-app listening, one row, no system overlay and no duck. The field is the listening surface: placeholder "Listening…" until the first word, then the words type in dimmer (partial, one every 250 ms from ~700 ms), and the final text takes normal ink ~400 ms after the last word. The mic chip goes dark, widens to 380 px and shows "Listening…", a pulsing ring and 4 level bars (shape and motion, not only color). A hint line under the field says "Speak now. Back to stop."; on error (`?micerr`) it says "Didn't catch that. Press the mic to try again." and the field shows the previous query again. Back, M or Enter on the chip stops listening (previous query restored). The first sample phrase is "reacher" (the owner's mis-hear test); the rest are in `MIC_PHRASES` (`search.js`). A transcript ending in " on TV" (any case, optionally led by play / open) fills OUR search box without that tail; " on YouTube" toasts "Opening YouTube search for X" and does not search here. Matching is case/accent-insensitive, word-prefix + substring, 1-edit typo for words of 4+ letters, over title (primary), cast and genre (secondary) and installed app names. About 15 search-only titles (`EXTRA` in `data.js`, Cinemeta data; providers FAKE) include Indian ones. Enter on a title opens the details sheet and Back returns to the search with focus kept; Enter on an app toasts "Opening Netflix"; Back from search returns to the Search button.

## Performance plan (the default profile; target Sony BRAVIA, Android 12, 2.85 GB RAM, ~80 MB free, Mali-G52, 1920x1080)

- 15 Movies + 15 Shows.
- Card images at small size (metahub `small`, about w300); hero and details backdrop at medium.
- Windowed image loading: every card visible on screen in the focused row, plus 1 either side, holds an image; the rows next to it keep 2; every other row is back to a gradient + title placeholder. The old hero image is dropped after the fade.
- No large blurred shadows: one small soft shadow (`0 4px 12px`); `?lowram` / R removes shadows entirely.
- Focus animation: transform only, 150 ms. Hero crossfade: opacity only, 150 ms.
- Debug overlay (D) shows loaded images, estimated decoded memory (w x h x 4 at displayed size) and last frame time against the budget: <= 10 full images, <= 16 MB.
- Installed apps match the real TV; Disney+ and SonyLIV show only as dimmed "Not installed" providers in the details sheet.

## Fake

Providers, prices and Stremio progress and the seeded launch history are invented (see `data.js`). Titles, overviews, casts and
images are real (Cinemeta). Images come from metahub, not TMDB w780/w1280 (no TMDB key needed).

## Trailer source

The mock embeds a real YouTube id per title (`trailer` in `data.js`, from Cinemeta `trailerStreams[].ytId`; `null` when none: the button then reads "Find trailer"). The Android build will use TMDB `/movie/{id}/videos` (type=Trailer, site=YouTube, prefer official, language en), fall back to Cinemeta trailers, then a YouTube search intent.

## Continue history

Only titles are recorded in `mock.recent` (Watch / a way to watch in the details sheet). Opening an app from the shelf or a search app tile never is.

## Focus spacing

Focused cards scale 1.05; with the focus ring this stays inside the gap between cards (28 px in Continue, 32 px in Movies / Shows), so a focused card never covers its neighbour.
