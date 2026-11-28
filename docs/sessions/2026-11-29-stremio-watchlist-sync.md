# Session 2026-11-29: Stremio key, Watchlist pull-key fix, Matrix on the row

Owner's Sony BRAVIA VH2 (Android 12). TV moved from 192.168.1.7 to **192.168.1.8** (port 5555; found by
subnet scan after .7 refused connections).

## Fixed

| Problem | Cause | Fix |
|---|---|---|
| Stremio Watchlist sync never ran; "Continue in Stremio" empty | `config.properties` had no `stremio_auth_key` line at all, so `Config.STREMIO_AUTH_KEY` baked as empty and `Stremio.hasKey()` was false | Key added to `config.properties` (gitignored, never committed); rebuilt, reinstalled (1.1.0) |
| Pulled Stremio titles could never display (would have blocked Matrix too) | Pull stored `movie:tt…` keys in order[], but `Title.key()`, the cache and `rebuild()` all match numeric `movie:603` keys, so resolved titles never matched | `Watchlist.doSyncStremio()` now canonicalizes pulls via `fetch()` (off the lock; failures retry next sync) with a `watchlist sync: no TMDB details` log |
| Matrix not in Watchlist | Above two | Pushed as `movie:603` via `tools/suggest.py`; verified Row 0 of 39, hero + backdrop render (screenshot) |

## Verified on the TV

- Watchlist status: 40 listed (was 38+2 held out), Matrix first; import logged `watchlist: sync 39 listed, 2 removed`, no skips.
- End-to-end pull proven: Avengers Endgame added in Stremio → next sync logged `+1 new from Stremio` and
  `movie:299534` joined the row (40 listed). No new JDK needed beyond `brew install openjdk@17` (temurin cask
  needs an interactive sudo password, so the formula was used; `JAVA_HOME=/opt/homebrew/opt/openjdk@17`).

## Open

- South Park (series) did **not** pull, and it is not a series bug: its library `_ctime` is 2026-10-21,
  a month before the first-sync marker, so the new-adds-only gate skips it by design (the library holds 289
  items; importing all of it would flood the 40-title row). Fix on the Stremio side: remove South Park from
  the Stremio Library and add it back (fresh `_ctime`), then open home. Endgame (`_ctime` tonight) pulled fine.
- "Continue in Stremio" still only shows titles with a playback position (library adds without one never show
  there, by design) and pulls stay new-adds-only (`_ctime` ≥ first-sync marker).
