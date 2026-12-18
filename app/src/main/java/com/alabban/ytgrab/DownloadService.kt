package com.alabban.ytgrab

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Runs one download as a foreground service.
 *
 * Without this, Android 12+ kills yt-dlp (a child process) a few seconds after the
 * app leaves the screen: the "phantom process" limit and the cached-app freezer only
 * spare apps that have something in the foreground. The ongoing notification is
 * that something; it also shows progress and a Cancel button outside the app.
 */
class DownloadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var wakeLock: PowerManager.WakeLock? = null
    private var running = false
    private var lastNotify = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            Downloader.cancel()
            return START_NOT_STICKY
        }
        val job = Session.pendingJob
        if (job == null || running) {
            if (!running) stopSelf()
            return START_NOT_STICKY
        }
        Session.pendingJob = null
        running = true

        createChannels(this)
        val first = progressNotification(job, getString(R.string.st_waiting), -1)
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_PROGRESS, first, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_PROGRESS, first)
        }
        // Keeps the CPU awake with the screen off; released in finish().
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ytgrab:download")
            .apply { acquire(3 * 60 * 60 * 1000L) }
        Interrupted.mark(this, job.details?.title ?: job.url)

        scope.launch { run(job) }
        return START_NOT_STICKY
    }

    private fun run(job: DownloadJob) {
        val result = try {
            val saved = Downloader.download(applicationContext, job.url, job.format, job.details, job.quality) { pct, eta, line ->
                Session.state.value = UiState.Working(job.what, pct, eta, line)
                val now = System.currentTimeMillis()
                if (now - lastNotify > 700) {
                    lastNotify = now
                    val text = when {
                        line == Downloader.WAITING_FOR_NETWORK -> getString(R.string.st_waiting_network)
                        pct > 0 -> "${pct.toInt()}%"
                        else -> getString(R.string.st_waiting)
                    }
                    notify(NOTIF_PROGRESS, progressNotification(job, text, pct.toInt()))
                }
            }
            UiState.Done(saved)
        } catch (e: YoutubeDL.CanceledException) {
            UiState.Failed(getString(R.string.st_cancelled), "")
        } catch (e: Exception) {
            Errors.explain(this, e, job.url).let { UiState.Failed(it.title, it.message) }
        }
        Session.state.value = result
        finish(job, result)
    }

    private fun finish(job: DownloadJob, result: UiState) {
        Interrupted.clear(this)
        stopForeground(STOP_FOREGROUND_REMOVE)
        when (result) {
            is UiState.Done -> notify(NOTIF_RESULT, doneNotification(result.file))
            is UiState.Failed -> if (result.title != getString(R.string.st_cancelled))
                notify(NOTIF_RESULT, failedNotification(job, result))
            else -> Unit
        }
        wakeLock?.let { if (it.isHeld) it.release() }
        running = false
        stopSelf()
    }

    /** Android 15 caps dataSync services at 6 h a day; stop cleanly instead of being killed. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        Downloader.cancel()
    }

    override fun onDestroy() {
        scope.cancel()
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    // ---- Notifications --------------------------------------------------------

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun progressNotification(job: DownloadJob, text: String, percent: Int): Notification {
        val cancel = PendingIntent.getService(
            this, 1, Intent(this, DownloadService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(job.details?.title ?: getString(R.string.st_downloading, job.what))
            .setContentText(text)
            .setProgress(100, percent.coerceIn(0, 100), percent <= 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(openAppIntent())
            .addAction(0, getString(R.string.cancel), cancel)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun doneNotification(file: SavedFile): Notification {
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(file.uri, contentResolver.getType(file.uri) ?: "*/*")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        val tap = PendingIntent.getActivity(this, 2, view, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, CHANNEL_RESULT)
            .setSmallIcon(R.drawable.ic_done)
            .setContentTitle(getString(R.string.st_done))
            .setContentText(file.name)
            .setContentIntent(tap)
            .setAutoCancel(true)
            .build()
    }

    private fun failedNotification(job: DownloadJob, result: UiState.Failed): Notification =
        NotificationCompat.Builder(this, CHANNEL_RESULT)
            .setSmallIcon(R.drawable.ic_error)
            .setContentTitle(result.title)
            .setContentText(job.details?.title ?: job.url)
            .setStyle(NotificationCompat.BigTextStyle().bigText(result.message))
            .setContentIntent(openAppIntent())
            .setAutoCancel(true)
            .build()

    private fun notify(id: Int, n: Notification) {
        runCatching { getSystemService(NotificationManager::class.java).notify(id, n) }
    }

    companion object {
        private const val ACTION_CANCEL = "com.alabban.ytgrab.CANCEL"
        private const val CHANNEL_PROGRESS = "downloads"
        private const val CHANNEL_RESULT = "finished"
        private const val NOTIF_PROGRESS = 1
        private const val NOTIF_RESULT = 2

        fun start(ctx: Context, job: DownloadJob) {
            Session.pendingJob = job
            ContextCompat.startForegroundService(ctx, Intent(ctx, DownloadService::class.java))
        }

        fun cancel(ctx: Context) {
            ctx.startService(Intent(ctx, DownloadService::class.java).setAction(ACTION_CANCEL))
        }

        fun createChannels(ctx: Context) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_PROGRESS, ctx.getString(R.string.channel_progress), NotificationManager.IMPORTANCE_LOW)
            )
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_RESULT, ctx.getString(R.string.channel_result), NotificationManager.IMPORTANCE_DEFAULT)
            )
        }
    }
}

/**
 * Remembers that a download is running. If the process dies anyway (low memory,
 * force-stop), the next launch can say so instead of showing nothing.
 */
object Interrupted {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("ytgrab", Context.MODE_PRIVATE)
    fun mark(ctx: Context, title: String) = prefs(ctx).edit().putString("activeDownload", title).apply()
    fun clear(ctx: Context) = prefs(ctx).edit().remove("activeDownload").apply()
    /** Returns the title of a download that never finished, and forgets it. */
    fun takeLeftover(ctx: Context): String? =
        prefs(ctx).getString("activeDownload", null)?.also { clear(ctx) }
}
