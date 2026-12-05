# IPTV Player for Android TV

The Mi Box build of the same player: Xtream Codes **and** M3U sources (URL or file),
Netflix-style rails, series with seasons/resume/up-next, VLSub subtitles, EPG,
downloads, a daily catalog refresh and a light/dark theme.

Feature-by-feature status against the desktop app: [`docs/PARITY.md`](docs/PARITY.md).
Build notes for the box itself: [`PLAN.md`](PLAN.md).

## Building

Requires Java 17+ and Gradle 8.x (`gradle assembleDebug`). No wrapper is committed.

Provider credentials are **never in the repository**. Put them in `local.properties`
(git-ignored) and they are baked in as `BuildConfig` fields at build time:

```properties
sdk.dir=/path/to/android-sdk
iptvHost=http://your-provider
iptvUser=your-username
iptvPass=your-password
```

Without those keys the build still succeeds; the app starts with no playlist and you
add one via **Settings ▸ Add playlist / Add M3U**.

## Prebuilt APK

`dist/iptv-debug.apk` is a **debug build with no credentials** — install it and add
your own playlist. It is debug-signed, so it is for sideloading, not the Play Store.
