package com.alabban.ytgrab

import android.app.Application
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async

class App : Application() {

    /** App-wide scope, so a download keeps going if the screen is recreated. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * Unpacking the bundled Python + yt-dlp + ffmpeg takes a few seconds on first
     * launch, so it runs off the main thread and the UI awaits it.
     */
    lateinit var engineReady: Deferred<Result<Unit>>
        private set

    override fun onCreate() {
        super.onCreate()
        engineReady = scope.async(Dispatchers.IO) {
            runCatching {
                YoutubeDL.getInstance().init(this@App)
                FFmpeg.getInstance().init(this@App)
            }.also { if (it.isSuccess) autoUpdateEngine() }
        }
    }

    /**
     * YouTube changes often and the yt-dlp built into the APK ages, so check for a
     * newer one at most once a day. People who never tap "Update" still get fixes.
     * Runs before the UI is told the engine is ready, so it never races a download.
     */
    private fun autoUpdateEngine() {
        val prefs = getSharedPreferences("ytgrab", MODE_PRIVATE)
        val last = prefs.getLong("lastEngineCheck", 0)
        if (System.currentTimeMillis() - last < 24L * 60 * 60 * 1000) return
        runCatching { Downloader.updateEngine(this) }
            .onSuccess { prefs.edit().putLong("lastEngineCheck", System.currentTimeMillis()).apply() }
    }
}
