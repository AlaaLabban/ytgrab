package com.alabban.ytgrab

import android.content.Context
import android.net.Uri

/** A failure we recognised ourselves, with its own message. */
class AppError(val kind: Kind) : Exception(kind.name) {
    enum class Kind { PLAYLIST, LIVE, NO_FORMATS }
}

/** Turns yt-dlp / Android failures into a sentence a non-technical person can act on. */
object Errors {

    fun isYouTube(url: String?): Boolean {
        val host = runCatching { Uri.parse(Downloader.extractUrl(url)).host }.getOrNull() ?: return false
        return host == "youtu.be" || host == "youtube.com" || host.endsWith(".youtube.com")
    }

    fun describe(ctx: Context, e: Throwable, url: String?): String {
        if (e is AppError) return when (e.kind) {
            AppError.Kind.PLAYLIST -> ctx.getString(R.string.err_playlist)
            AppError.Kind.LIVE -> ctx.getString(R.string.err_live)
            AppError.Kind.NO_FORMATS -> ctx.getString(R.string.err_no_formats)
        }
        val msg = e.message.orEmpty()
        val err = msg.lines().lastOrNull { it.contains("ERROR") }?.substringAfter("ERROR: ")
        val plain = when {
            msg.contains("Unsupported URL") -> "That link isn't a YouTube video."
            msg.contains("Private video") -> "This video is private."
            msg.contains("Sign in to confirm your age") -> "This video is age-restricted and can't be downloaded."
            msg.contains("Video unavailable") -> "This video is unavailable."
            msg.contains("Failed to resolve") || msg.contains("timed out", true) ||
                msg.contains("Network is unreachable") || msg.contains("Connection refused") ->
                "Couldn't reach YouTube. Check your internet connection."
            !isYouTube(url) -> "That doesn't look like a YouTube video link."
            else -> err ?: msg.lines().firstOrNull().orEmpty()
        }
        return plain.take(240) + "\n\n" + ctx.getString(R.string.hint_try_update)
    }
}
