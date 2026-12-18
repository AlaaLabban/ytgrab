<div align="center">

# 📥 YTGrab

**Save YouTube videos and music to your Android phone.**
Free · no ads · no account · works right on your phone.

<a href="https://github.com/AlaaLabban/ytgrab/releases/latest/download/YTGrab.apk"><b>⬇️ Download YTGrab for Android</b></a>

<img src="docs/home.png" width="230" alt="YTGrab home screen">&nbsp;
<img src="docs/choose-quality.png" width="230" alt="Choosing a quality">&nbsp;
<img src="docs/saved.png" width="230" alt="Video saved">

</div>

---

## Install (about 1 minute)

1. **On your Android phone**, tap the download link above.
   *Reading this on a computer? Scan this with your phone's camera:*

   <img src="docs/download-qr.png" width="140" alt="QR code to download YTGrab">

2. When it finishes, tap **Open** (or find **YTGrab.apk** in your Downloads).
3. If your phone says it **can't install apps from this source**, tap **Settings**, turn on
   **Allow from this source**, then go back and tap **Install**.
4. If Google shows a warning about an **unknown app**, tap **More details → Install anyway**.
   This happens with every app that isn't from the Play Store.

That's it. Open **YTGrab** from your home screen.

> Needs Android 10 or newer. The app is about 100 MB because the downloader is built in.

## How to use it

**The easy way:** in the **YouTube app**, tap **Share** under a video and choose **YTGrab**.

**Or:** copy a YouTube link, open YTGrab and tap the 📋 icon to paste it.

Then:

1. Choose **Video** or **Audio** (for music or podcasts).
2. Tap **Download**.
3. For video, pick a quality. Not sure? Choose the one marked **Best choice**.
   It looks sharp and plays on every phone.

You can switch apps or lock your phone while it downloads: a notification shows the progress
and tells you when it's done. (The first time, allow YTGrab to show notifications.)

Your files go to the **Downloads › YTGrab** folder. Open them with the **Files** app,
or tap **Play** / **Share** straight from YTGrab. Songs keep their title, artist and cover picture.

## Questions

**A download stopped working?**
YouTube changes things now and then. YTGrab updates itself once a day, but you can tap
**Update** at the bottom of the screen and try again.

**Why isn't it on the Google Play Store?**
Google doesn't allow YouTube downloaders there, so you install it from this page instead.

**Can I download a whole playlist?**
Not yet: YTGrab saves one video at a time. Open a video from the playlist and share that.

**What do the qualities mean?**
Bigger numbers look sharper but take more space. **720p** is fine for a phone screen,
**1080p** is great on a TV. Options marked *needs a newer phone* may stutter on older phones.

**Is it safe?**
YTGrab has no ads, no tracking and no account. It only talks to YouTube, and to GitHub
when it updates its downloader. All of its code is on this page for anyone to check.

**Does it work in Arabic?**
Yes. If your phone is set to Arabic, YTGrab is too.

**Updating YTGrab:** download the newest version from the link above and install it.
Your settings and files stay as they are.

---

Please download only videos you have the right to keep, and support the creators you enjoy.

<details>
<summary><b>For developers</b></summary>

Kotlin, Material 3. Downloads run on the phone with
[yt-dlp](https://github.com/yt-dlp/yt-dlp) via
[youtubedl-android](https://github.com/JunkFood02/youtubedl-android), which bundles Python,
ffmpeg and QuickJS. Files are saved through MediaStore, so the app needs no storage permission.

```bash
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Release builds are signed with a key referenced by a git-ignored `keystore.properties`.
Without it, release builds fall back to the debug key.

Licensed under [GPL-3.0](LICENSE).
</details>
