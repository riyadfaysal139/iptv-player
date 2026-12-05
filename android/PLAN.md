# IPTV Player: 100 ms first-content + minimalist launcher — plan

Status: proposal. Written after measuring the running app and reviewing
[IshanaySharma/tv-ui-minimalist](https://github.com/IshanaySharma/tv-ui-minimalist).

---

## 1. Where the time actually goes (measured, not guessed)

Provider API, measured from the LAN against the real account:

| Call | Time | Payload |
|---|---|---|
| `get_live_categories` | 0.60 s | 14 KB |
| `get_live_streams&category_id=7104` (one category) | 0.42 s | 4.8 KB |
| **`get_live_streams` (no category = "All")** | **1.41 s** | **8.27 MB** |
| `get_vod_categories` | 0.39 s | 9.9 KB |
| `get_series_categories` | 0.40 s | 8.6 KB |

Device (Mi Box, 2 GB, Amlogic S905X, 32-bit userspace):

| Metric | Value |
|---|---|
| Cold start to first activity frame (`am start -W`) | 2202 ms |
| Warm start (activity already alive) | 463 ms |
| TV tab time, user-reported | 10–20 s |

### Root causes, in order of impact

1. **The default category is "All".** `applyCategories()` selects index 2, which is
   `category_id = null` → `get_live_streams` with no filter → **26,146 channels, 8.3 MB JSON**,
   then a `JSONArray` of 26k `JSONObject`s on the device's CPU, then 26k model objects.
   That alone is the 10–20 s.
2. **Nothing is persisted.** `Cache.java` is process memory only. Every cold start and every
   `force-stop` re-fetches categories and items from the network.
3. **Only the first category of each kind is warm.** Any other category is a network hit
   (0.42 s LAN, but 1–3 s over the real uplink) before a single card can be drawn.
4. **Images are network-fetched on bind**, memory-cached only (60-image prefetch, 2 threads).
   Cold process = every logo is a fresh HTTP request, and some hosts redirect http→https.
5. The API itself is fine: categories are 14 KB and one category is 4.8 KB. The app is slow
   because it asks for the wrong thing and remembers nothing.

---

## 2. Service levels we will hold ourselves to

| Path | Target | How it is proven |
|---|---|---|
| Warm start → first visible rail | **≤ 100 ms** | in-app timestamps + `am start -W` |
| Tab switch with disk snapshot | **≤ 120 ms** | in-app timestamps |
| Search screen open | **≤ 100 ms** | in-app timestamps |
| Category switch (cached) | **≤ 100 ms** | in-app timestamps |
| Cold start with disk cache (process dead) | ≤ 600 ms | `am start -W` + timestamps |
| First-ever install | skeleton ≤ 100 ms, first rail ≤ 1.5 s | timestamps |
| Janky frames during navigation | < 5 % | `dumpsys gfxinfo` |

"First visible" means: wallpaper/hero frame, the category rail, and the first row of cards
are on screen. It does **not** mean every image is decoded — card titles and placeholders
count, and that is the only way 100 ms is achievable.

---

## 3. Architecture

### 3.1 Three cache layers

| Layer | Contents | Read cost | Lifetime |
|---|---|---|---|
| **L0 memory** | categories, current category items, decoded bitmaps | µs | process |
| **L1 disk snapshot** | categories + per-category item lists + image files | 1–15 ms | 24 h TTL, kept across reboots |
| **L2 network** | provider API | 0.4–3 s | on miss / stale |

Rule: **render from L1 first, always.** Network only refreshes in the background
(stale-while-revalidate). A tab never waits on a socket.

### 3.2 Disk snapshot layout

```
files/cache/
  meta.json                     {version, host, user, updatedAt, kinds:{...}}
  categories_<kind>.json        14 KB, written atomically
  items_<kind>_<catId>.json     first 100 items per category (names, ids, icons, rating, ext)
  images/<sha1-of-url>.webp     320 px, RGB_565 → webp, 50 MB budget, LRU
  last_screen.json              last tab + category + first rail item ids (for instant restore)
```

- Atomic writes: write `foo.json.tmp` → `fsync` → `rename`. A crash never leaves a torn file.
- Versioned by `host + user`: changing provider credentials invalidates everything.
- TTL 24 h; stale data still renders, refresh happens silently.
- Cap: 50 MB for images, 5 MB for JSON. Eviction on open.

### 3.3 What gets synced, and when

A `SyncWorker` (plain `HandlerThread`; no WorkManager dependency needed) runs:
- after first successful network load of a kind, for the remaining categories;
- on app start if `updatedAt` older than 24 h;
- only on Wi-Fi if the network is metered (optional).

Per category it stores the **first 100 items** — exactly what one screen shows — not the whole
list. Full lists are fetched lazily only when the user scrolls past 100 or opens "All".

### 3.4 "All" must stop being a synchronous, full fetch

- Default selection becomes the **first real category**, not "All".
- "All" stays available but is served from disk if present; otherwise it shows the first 100
  immediately and streams the rest into the list in background batches (`notifyItemRangeInserted`),
  never blocking the first frame.
- Hard cap on the synchronous path: if a list is larger than 200 items, the UI binds the first
  200 and pages the rest.

### 3.5 Images

Add a disk image cache (Coil with a custom OkHttp fetcher, or a small `DiskLruCache` if we want
zero new dependencies). Keyed by URL hash, stored as 320 px webp, 50 MB LRU, read on the binder
thread pool. Prefetch only what is on screen plus one row.

### 3.6 First-frame path (the 100 ms budget)

Measured budget for `onCreate → first frame` on warm start:

| Step | Budget |
|---|---|
| theme + inflate shell (cached layout) | 20 ms |
| read `last_screen.json` + `categories_<kind>.json` (≈15 KB) | 5 ms |
| build 8 category rows + 12 cards from L1 | 25 ms |
| first frame drawn (titles + placeholders) | **50–70 ms** |
| images decode from disk (async, after frame) | ≤ 200 ms post-frame |
| network revalidate | 300–1500 ms, silent |

Cold start (process dead) adds ~220 ms of Android/ExoPlayer/Activity bootstrap that we cannot
remove — hence the 600 ms cold target and the explicit "warm ≤100 ms" claim.

---

## 4. Launcher: what we take from `tv-ui-minimalist`

That project is a **native Java Android launcher** (minSdk 26, no `INTERNET` in the launcher
itself), forked from Clean Your TV, with a liquid-glass clock, a floating app row, a weather
add-on via ContentProvider, a 21-package `pm disable-user` debloat list, and a measured
2 % janky-frame home. It is a very good fit — same stack as this app.

**Decision: build our own launcher in this repo, borrowing the approach (not the code).**
Reasons: their launcher is wired to TCL hardware quirks (vendor keycodes 4062/4065/4099/4160,
`setupwraith` Home race, TCL autostart op). None of that applies to the Mi Box, and we already
own the pieces they rebuilt (ADB access, debloat, our app as HOME).

Features, in their order of cost:

1. **Home** — wallpaper (static webp), glass-style clock, date, weather line.
2. **One row of app tiles**: IPTV Player, SmartTube, plus Settings and a Files shortcut.
3. **Files** — a minimal `ACTION_OPEN_DOCUMENT`-style list of `/sdcard/Download` + USB, opened
   from a tile. Not a full file manager.
4. **Weather** — either their ContentProvider add-on (needs its own app + `INTERNET`) or a
   single HTTPS call from the launcher with a 30-minute cache. Start with the latter;
   `tv-ui-minimalist` only split it out because of TCL autostart policy.
5. **Remote keys** — must keep Up/Down/Left/Right/OK/Back; no key filtering (their measured
   finding: filtering breaks volume key-repeat).

Integration rules:
- Launcher becomes the only HOME activity; our IPTV app is a normal app with a tile.
- The IPTV app stops being HOME (it currently is) so the launcher owns boot/wake.
- Keep the stock Google TV launcher installed but disabled, as now.
- IPTV and SmartTube launch via explicit intents (`org.smarttube.stable/…SplashActivity`).

Rejected: a WebView/web-tech launcher. On this box the WebView is ~40–60 MB RSS and the GPU
path is slow; their native launcher already proves a Java launcher can idle at 2 % jank.

---

## 5. Work plan

### Phase 1 — Disk snapshot cache (biggest single win)
- `CacheStore.java`: atomic JSON read/write, versioning, TTL, size caps.
- `Cache.java` becomes L0 over `CacheStore`.
- Synchronous load of categories + current category from disk in `onCreate`.
- **Acceptance:** force-stop → open TV tab with disk cache present → first cards ≤120 ms
  (timestamps in logcat); no network needed to render.

### Phase 2 — Kill the "All" fetch
- Default category = first real one.
- "All" pages from disk / progressive batches.
- Remove whole-list `notifyDataSetChanged`; use range inserts.
- **Acceptance:** tab switch never exceeds 200 ms; no `get_live_streams` without
  `category_id` on the render path (verified in a network log).

### Phase 3 — Image disk cache + prefetch
- Add disk cache behind `ImageLoader`; prefetch first visible row + next row.
- **Acceptance:** cold process → cards show artwork from disk within 250 ms of first frame;
  cache size ≤50 MB.

### Phase 4 — Background sync
- On first successful category load, sync the rest in background (first 100 each), persist.
- **Acceptance:** second launch of any category is a disk hit; `meta.json` `updatedAt` moves.

### Phase 5 — Launcher
- New module/launcher activity (clock, wallpaper, tiles, weather, files).
- Make it HOME; IPTV app gets a tile; SmartTube already has an entry point.
- **Acceptance:** boot/wake lands on launcher in ≤400 ms; 0–2 % janky frames idle; both apps
  launch from tiles with the remote.

### Phase 6 — Perf regression tests
- Extend `tests/smoke.sh` with thresholds: cold start, warm start, tab switch, search open.
- A `tests/perf.sh` that runs each scenario 5× and prints p50/p90.
- CI-style failure on regression.

---

## 6. Measurement harness

- In-app: `Perf.mark("home_first_frame")` logging `System.nanoTime()` deltas to logcat.
- `am start -W` for process-level cold/warm numbers.
- `dumpsys gfxinfo <pkg>` reset → scripted key run → janky frames + p90.
- Every phase gate is a script in `tests/`, with the number written in the plan table above.

---

## 7. Risks and rollback

| Risk | Mitigation |
|---|---|
| Disk cache shows stale channels | 24 h TTL + "Refresh" on the tab header; stale data still renders |
| Cache bloat on a 5 GB box | 50 MB image cap, 5 MB JSON cap, LRU eviction |
| Provider rate limits / HTTP 458 | single-flight sync, backoff, never block UI on network |
| Launcher becomes HOME and something breaks | keep IPTV app installed; `pm set-home-activity` reverts instantly |
| Disabled system packages break a feature | every disable has a matching `pm enable` command in `device/debloat.md` |

---

## 8. Suggested order

1. **Phase 1 + 2 together** — a single afternoon of work and it removes both the 10–20 s tab
   wait and the "All" fetch. This is what makes the app feel instant.
2. **Phase 3** — makes artwork appear immediately instead of popping in.
3. **Phase 4** — makes it stay fast after reboots.
4. **Phase 5** — launcher, once the app is fast enough that the launcher is the only remaining
   slow surface.
5. **Phase 6** — locks it in.

---

## 9. Revision (navigation-priority loading, 50 ms target)

The target is now stricter than §2: **every tab's first visible content under 50 ms**, warm.
That cannot be met by "load the tab then wait"; it needs the app to predict and pre-stage
exactly what the user is about to open, driven by their navigation.

### 9.1 Priority model

Every piece of content has a priority derived from the user's position:

| Priority | Content | Where it runs |
|---|---|---|
| P0 | Tab being opened, its selected category, first 12 items | synchronous: memory → disk → (never network) |
| P1 | The other tabs' categories + their first category's first 12 items | background, immediately after P0 paints |
| P2 | Remaining categories of the current tab (first 100 items each) | background, idle |
| P3 | Remaining tabs' categories (first 100) | background, idle, only on Wi-Fi |
| P4 | Full lists beyond 100 items | on demand only |

Two executors: `userPool` (2 threads) for P0/P1, `bgPool` (1 thread, THREAD_PRIORITY_BACKGROUND)
for P2–P4. Background work yields to anything the user touches.

### 9.2 The 50 ms path

- `selectTab()` starts a timer, then renders **only from memory or disk** — a network call is
  never allowed on this path.
- Disk artefacts that make it possible: `categories_<kind>.json` (~14 KB) and
  `items_<kind>_<cat>.json` (first 100, ~20 KB). Read + parse is single-digit ms.
- Cards are built from that snapshot; images come from the disk image cache by URL hash.
- First frame target: 50 ms total from tab focus to `notifyItemRangeInserted` + next frame.
- If a snapshot is missing, show the category rail + placeholders immediately and fill in.
- Instrumentation: `Log.i("PERF", "tab=<kind> ms=<n>")` around the path, and a `tests/perf.sh`
  that drives the remote and reads those logs.

### 9.3 User-navigation-first sync

The sync worker no longer walks kinds in fixed order. It walks them in the order the user has
visited tabs, and re-orders on every tab change: the tab just used becomes first in the queue,
the previously used one second, and so on. Long-press/OK on a category moves that category to
P1. Nothing is fetched that the user is not demonstrably near.

### 9.4 Acceptance

- p50 and p90 of `PERF tab=*` over 20 switches: **< 50 ms**, with disk cache warm.
- Cold process: first frame ≤ 600 ms; tab switch after that < 50 ms.
- No network `get_*_streams` call on the tab-switch path (assert via logcat).

---

## 10. Result (measured)

Implemented: `CacheStore` disk snapshots (atomic JSON, 24 h TTL), a persistent
RecyclerView pane per tab pre-warmed invisibly at startup, "render only if the list
actually changed", and no network on the switch path.

Device numbers from `tests/perf.sh` (20 sweeps across Home → TV → Movies → Series → back):

| Metric | Before | After |
|---|---|---|
| Tab data path (`cats_ms` + `items_set_ms`) | 10–20 s (network "All") | 2–13 ms |
| Tab switch, warm (p50 / p90 / max) | 300–440 ms | **12 / 17 / 20 ms** |
| Cards inflated on a switch | 10–13 | 0 (unchanged) |
| Cold start (`am start -W`) | 2202 ms | 1880 ms |

Gate: `tests/perf.sh` fails the build if p90 or max ≥ 50 ms. It currently passes with
p50 12 ms, p90 17 ms, max 20 ms.

Also fixed while verifying: Back on HOME used to finish the activity and expose the
task underneath (it now does nothing, as a launcher should).

### 10.1 Re-verification (round 2)

`tests/perf.sh` (25 samples across live/vod/series, 20 s warm-up):

```
COUNT=25  P50=20ms  P90=25ms  MAX=32ms   budget 50ms   PASS
```

Gate fixes this round: the script now keeps the last 60 samples instead of
`SWITCHES` (a 4-sweep run was silently reporting only 4 samples), and it fails
if fewer than 10 samples are collected. Unit tests 14/14, on-device smoke 8/8.
