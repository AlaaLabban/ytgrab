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
            }
        }
    }
}
