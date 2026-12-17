# YTGrab

A small Android app that downloads YouTube videos (MP4) or audio (M4A) **entirely on the phone**,
no server involved. Paste a link, or tap **Share → YTGrab** in the YouTube app.
Files land in `Download/YTGrab`.

<img src="docs/screenshot.png" width="260" alt="YTGrab after a download"> <img src="docs/quality-picker.png" width="260" alt="Choosing a resolution">

## How it works

- [youtubedl-android](https://github.com/JunkFood02/youtubedl-android) 0.18.1 bundles Python, **yt-dlp**,
  **ffmpeg** and **QuickJS** (which yt-dlp uses to solve YouTube's JavaScript challenges) inside the APK.
- **Pick the resolution:** for video, YTGrab first asks YouTube which formats exist and shows one row per
  resolution (144p up to 2160p, 60 fps where offered) with its codec and estimated size.
  Each row prefers **H.264**, then VP9, then AV1. The highest H.264 option (usually 1080p) is marked
  *Recommended*, because it plays on every phone; above 1080p YouTube only offers VP9/AV1.
- The chosen video track is merged with M4A audio into one `.mp4` named `… [id] 720p.mp4`.
  The format lookup is reused for the download (`--load-info-json`), so YouTube is queried once.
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
