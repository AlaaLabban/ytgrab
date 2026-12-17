# YTGrab

A small Android app that downloads YouTube videos (MP4) or audio (M4A) **entirely on the phone**,
no server involved. Paste a link, or tap **Share → YTGrab** in the YouTube app.
Files land in `Download/YTGrab`.

<img src="docs/screenshot.png" width="280" alt="YTGrab after a download">

## How it works

- [youtubedl-android](https://github.com/JunkFood02/youtubedl-android) 0.18.1 bundles Python, **yt-dlp**,
  **ffmpeg** and **QuickJS** (which yt-dlp uses to solve YouTube's JavaScript challenges) inside the APK.
- Video: prefers **H.264 + AAC** (`avc1`), merged to one `.mp4`, so it plays on every phone.
  Up to 1080p, the highest YouTube serves in H.264.
- Audio: best audio track, saved as `.m4a`.
- Saved through **MediaStore**, so it needs no storage permission (Android 10+).
- **Update yt-dlp** pulls the latest stable yt-dlp from GitHub. Use it whenever YouTube downloads
  start failing.

## Build

Requires JDK 17 and the Android SDK (`local.properties` → `sdk.dir`).

```bash
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The APK is ~106 MB because it carries Python and ffmpeg for two CPU types (arm64-v8a, armeabi-v7a).

## Tested (2026-12-18, Android 15 arm64 emulator)

| Test | Result |
|---|---|
| Share link from another app → Download (video) | ✅ `Me at the zoo` 19 s MP4 |
| Audio mode | ✅ 309 kB M4A |
| Update yt-dlp | ✅ bundled → 2026.12.12 |
| Full-length video after update | ✅ Rick Astley, 3:33, 1920×1080 H.264 + AAC, 84 MB |

For personal use only; respect YouTube's terms and creators' rights.
