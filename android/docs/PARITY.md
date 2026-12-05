# Android ↔ desktop parity

Reference: `~/iptv-player` (PySide6 + libVLC, 17,598 lines).
This app: `~/iptv-android` (Java + media3, ~4k lines).

Status: **done** = implemented and verified on the Mi Box · **partial** = works but not
full parity · **missing** = not implemented.

| Feature | Desktop | Android | Status / evidence |
|---|---|---|---|
| Home: Continue Watching rail, all kinds | yes | yes | **done** — first Home rail, 3 per kind; verified with seeded live/movie/series |
| Home: Favourites rail, all kinds | yes | yes | **done** — second Home rail, 10 per kind; verified on screen |
| Home: rails per kind (live / films / shows) | yes | live + cached film/show rails; paging brings in film rails | **done** (4K VOD rail appeared on Home) |
| Home: paging | yes (scroll) | "More channels, films & shows" row | **done** (activated: 6 rails appended, count rose) |
| Home: row reorder | yes | ▲ ▼ beside each rail heading, order saved in `home_order` | **done** (moved Netflix Series down; Amazon Prime held its place after relaunch) |
| Home: pin rows / ✕ remove | yes | ＋/✕ on any category row; pinned rails render first with ✕ | **done** (tapped ＋ on a category → `live\|7104` stored; tapped ✕ → removed; pinned rail rendered with ▲▼✕) |
| Home: "See all" per row | yes | opens the owning tab and selects the category | **done** (4K VOD → Movies tab, category selected) |
| Playlists: local M3U file | yes | Settings ▸ Add M3U file (path), `M3uSource` reads `file://`/paths | **done** — `/sdcard/Download/sample.m3u` switched in: Home rails `Local \| Test` (Sample Channel One/Two) and `Local \| Movies` (Sample Movie) |
| Playlists: multiple sources, add / switch / delete | yes | Xtream **and** M3U URL (Settings ▸ Add M3U); switch clears cache | **done** — M3U active: cache keys became `items_live_LIVE \| Christmas 2026` |
| Category tree with groups + pins | yes | groups by `parent_id` when present (children named `Parent · Child`); pins per category row | **done** — `CategoryTreeTest` 3/3; this provider is flat (0/198 live, 0/134 VOD, 0/124 series have a parent), so the sidebar legitimately shows a flat list |
| Master search with filters | yes | yes | **done** (three rails: TV/MOVIES/SERIES) |
| Series: seasons + episode list | yes (season tabs) | season step first ("Season 1 (22 episodes)"), then that season's episodes | **done** — 54017 showed 4 seasons; Season 2 opened only S2 episodes |
| Series: per-show resume | yes | yes | **done** — `▶ S1E3` moved to top after playing (verified) |
| Series: autoplay next episode | yes | dialog on `STATE_ENDED`; `EpisodeCatalog.nextAfter()` walks season→episode JSON | **done** — on device: `NEXT: current=S2E25 … -> next=S3E1 … Phoebe vs. Max: The Sequel`, dialog showed `Up next / S3E1 … / CANCEL / PLAY`; `EpisodeCatalogTest` 4/4 |
| Playback: transport controls | yes | media3 bar + custom −10s/+10s chips | **done** — logs `seek -10000 -> 29618/142766`, `seek 10000 -> 43035/142766` |
| Playback: speed | yes | Playback ▸ Speed 0.75–2× | **done** (log: `speed=2.0`) |
| Playback: aspect (fit/fill/zoom) | yes | Playback ▸ Aspect | **done** (log: `resize=3`, `resize=4`) |
| Playback: keep screen on | yes | `FLAG_KEEP_SCREEN_ON` in player | **done** |
| Playback: PiP | yes | Playback ▸ Picture in picture | **blocked by platform** — adb: `mSupportsPictureInPicture=false isResizeable=false` even with `supportsPictureInPicture` + `resizeableActivity`; Android TV does not support PiP |
| Downloads (offline) | yes | "⬇ Download for offline" in the sheet; Settings ▸ Downloads library | **done** — 25 MB written to `files/downloads`, row played locally (Amlogic decoder active) |
| Subtitles: VLSub, auto, language switch | yes | yes | **done** (track attached, switch verified: en→pob) |
| Catalog sync / refresh | yes (daily) | AlarmManager daily job + run-if-due on launch + manual "Refresh catalog"; snapshots expire at 24 h | **done** — alarm registered (`repeatInterval=86400000`), launch path logged `SYNC: daily catalog refresh` and stamped `last_daily_sync` |
| APK updater | yes | Settings ▸ Check for updates: fetch JSON manifest `{version,url,notes}`, compare `versionName`, offer download | **done (check + offer)** — verified against a live manifest: `Update available · 1.1` / LATER / DOWNLOAD. Silent self-install is impossible on Android; the download URL opens externally |
| EPG | yes | `get_short_epg` in the channel sheet, base64 titles decoded | **done** — real guide rendered: `18:00 Check Fixtures`, `19:00 No Data`, `20:00 Check Fixtures` (stream 356436) |
| Settings screen | yes | playlists, refresh/downloads, theme, system settings | **done** |
| Theme switch | yes | Settings ▸ Theme toggles the app palette incl. hero | **done** — light: cream hero card with dim ink, light rails/cards; dark: `#141414` with hero gradient; both captured, player chrome stays dark by design |

## Notes
- M3U support streams the playlist with caps (3,000 live + 3,000 VOD + 1,500 series).
  `/movie/` entries populate the Movies tab (verified: `4K VOD | English`, `VOD | English 2026`).
- M3U **series tree**: for Xtream-served playlists (`get.php?username=…&password=…`) the
  source now delegates series to the provider JSON API — Series tab verified with M3U active
  (`Netflix Series`, `Amazon Prime`, `Indian Daily Soap`, …). Generic M3U falls back to the
  capped parser (`parseSeriesTitle`, `M3uSeriesParseTest` 3/3).
- Update manifest URL is a pref (`update_url`, default `http://192.168.3.4:8765/update.json`)
  so a real release feed can be pointed at without a rebuild.
- External edits to `shared_prefs/iptv.xml` sometimes lose a race with the app flushing its
  own copy, so playlist switches must go through Settings (that path is reliable).
- Fixed a header regression found while testing: the M3U host URL was printed in the chip and
  pushed the TV/Movies/Series tabs off-screen; the chip now shows the playlist label and is
  width-capped (`Series` tab back at x≈1458–1608).
- Playlists are plain JSON in app prefs (passwords not in a keychain) — Android has no
  keychain equivalent for this; note it as a security gap.
- VOD streams return **HTTP 458** from the provider, so movie/series playback is
  verified only where a URL could be resolved; resume/UI paths are tested with
  the picker and cached catalogs.
- Home loads progressively: live rails first (log: `kind=live cats=198 rails=6`, ~1.3 s),
  then cached film/show rails; a cold VOD category never blocks the first paint.
- The rail container shows personal rails first, so provider rails sit below the fold —
  expected, verified by scrolling.
- Cold start (cache wiped) is slow: Home fetches its first-page categories in parallel
  (4 threads, 8 s cap each); with a warm disk cache rails appear in ~1.3 s.
