package com.alabban.ytgrab

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File

enum class Format(val label: String) { VIDEO("Video (MP4)"), AUDIO("Audio (M4A)") }

data class SavedFile(val name: String, val uri: Uri, val sizeBytes: Long)

/**
 * Runs yt-dlp on the phone itself. Files are written to the app's private
 * folder first, then copied into the public Download/YTGrab folder through
 * MediaStore, which needs no storage permission on Android 10+.
 */
object Downloader {

    const val PUBLIC_SUBDIR = "YTGrab"
    private const val PROCESS_ID = "ytgrab-download"

    private fun workDir(ctx: Context): File =
        File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "work").apply { mkdirs() }

    fun download(
        ctx: Context,
        url: String,
        format: Format,
        onProgress: (percent: Float, etaSeconds: Long, line: String) -> Unit,
    ): SavedFile {
        val dir = workDir(ctx)
        dir.listFiles()?.forEach { it.deleteRecursively() }   // leftovers from a cancelled run

        val request = YoutubeDLRequest(url).apply {
            addOption("--no-playlist")
            addOption("--no-mtime")
            addOption("--newline")
            addOption("-o", "${dir.absolutePath}/%(title).150B [%(id)s].%(ext)s")
            when (format) {
                Format.VIDEO -> {
                    // Prefer H.264 (avc1): every phone can play it in hardware. Plain
                    // [ext=mp4] lets YouTube hand back AV1, which older phones stutter on.
                    addOption("-f", "bv*[vcodec^=avc1]+ba[ext=m4a]/bv*[ext=mp4]+ba[ext=m4a]/b[ext=mp4]/bv*+ba/b")
                    addOption("--merge-output-format", "mp4")
                }
                Format.AUDIO -> {
                    addOption("-f", "ba[ext=m4a]/ba/b")
                    addOption("-x")
                    addOption("--audio-format", "m4a")
                }
            }
        }

        YoutubeDL.getInstance().execute(request, PROCESS_ID, onProgress)

        val produced = dir.listFiles()
            ?.filter { it.isFile && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") }
            ?.maxByOrNull { it.length() }
            ?: error("yt-dlp finished but produced no file")

        return try {
            publish(ctx, produced, format)
        } finally {
            dir.listFiles()?.forEach { it.deleteRecursively() }
        }
    }

    fun cancel() {
        YoutubeDL.getInstance().destroyProcessById(PROCESS_ID)
    }

    private fun publish(ctx: Context, file: File, format: Format): SavedFile {
        val mime = when {
            file.extension.equals("mp4", true) -> "video/mp4"
            file.extension.equals("m4a", true) -> "audio/mp4"
            file.extension.equals("webm", true) ->
                if (format == Format.AUDIO) "audio/webm" else "video/webm"
            else -> "application/octet-stream"
        }
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, file.name)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$PUBLIC_SUBDIR")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val resolver = ctx.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error("Could not create the file in Downloads")
        try {
            resolver.openOutputStream(uri)!!.use { out ->
                file.inputStream().use { it.copyTo(out, 1 shl 20) }
            }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        return SavedFile(file.name, uri, file.length())
    }

    /** The library only records a version after an in-app update; before that it's the bundled build. */
    fun engineVersion(ctx: Context): String =
        YoutubeDL.getInstance().version(ctx) ?: "bundled with the app"

    /** Pulls the newest stable yt-dlp from GitHub — the fix when YouTube changes something. */
    fun updateEngine(ctx: Context): YoutubeDL.UpdateStatus? =
        YoutubeDL.getInstance().updateYoutubeDL(ctx, YoutubeDL.UpdateChannel.STABLE)

    /** Pulls a YouTube (or any http) link out of shared text such as "Check this out https://youtu.be/…". */
    fun extractUrl(text: String?): String? =
        text?.let { Regex("""https?://\S+""").find(it)?.value?.trimEnd('.', ',', ')') }
}
