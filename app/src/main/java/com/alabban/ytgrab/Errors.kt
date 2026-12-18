package com.alabban.ytgrab

import android.content.Context
import android.net.Uri

/** A failure we recognised ourselves, with its own message. */
class AppError(val kind: Kind, val args: List<Long> = emptyList()) : Exception(kind.name) {
    enum class Kind { PLAYLIST, LIVE, NO_FORMATS, NO_SPACE }
}

/** What the user sees: a short title and one sentence that says what to do. */
data class Problem(val title: String, val message: String)

/**
 * Turns yt-dlp / Android failures into words a non-technical person can act on.
 * "Tap Update" is only suggested when updating can actually help.
 */
object Errors {

    fun isYouTube(url: String?): Boolean {
        val host = runCatching { Uri.parse(Downloader.extractUrl(url)).host?.lowercase() }.getOrNull() ?: return false
        return host == "youtu.be" || host == "youtube.com" || host.endsWith(".youtube.com") ||
            host.endsWith("youtube-nocookie.com")
    }

    private fun Context.p(title: Int, message: Int, vararg args: Any) =
        Problem(getString(title), getString(message, *args))

    fun explain(ctx: Context, e: Throwable, url: String?): Problem = with(ctx) {
        if (e is AppError) return when (e.kind) {
            AppError.Kind.PLAYLIST -> p(R.string.t_cant_download_link, R.string.err_playlist)
            AppError.Kind.LIVE -> p(R.string.t_live, R.string.err_live)
            AppError.Kind.NO_FORMATS -> p(R.string.st_failed, R.string.err_no_formats)
            AppError.Kind.NO_SPACE -> if (e.args.size == 2) p(R.string.t_no_space, R.string.err_no_space,
                android.text.format.Formatter.formatShortFileSize(this, e.args[0]),
                android.text.format.Formatter.formatShortFileSize(this, e.args[1]))
            else p(R.string.t_no_space, R.string.err_no_space_generic)
        }
        val msg = e.message.orEmpty()
        fun has(vararg needles: String) = needles.any { msg.contains(it, ignoreCase = true) }

        when {
            // yt-dlp was killed or exited without a word (process death, OOM).
            msg.isBlank() -> p(R.string.t_stopped, R.string.err_stopped)
            has("No space left", "ENOSPC", "Errno 28") ->
                p(R.string.t_no_space, R.string.err_no_space_generic)
            has("Errno 7", "Errno 101", "Errno 104", "Errno 110", "Errno 111", "Errno 113",
                "No address associated", "Failed to resolve", "Name or service not known",
                "Network is unreachable", "timed out", "Connection reset", "Connection refused",
                "Connection aborted", "Remote end closed", "IncompleteRead", "TransportError",
                "Unable to download API page", "Unable to download webpage") ->
                p(R.string.t_offline, R.string.err_offline)
            has("Private video") -> p(R.string.t_private, R.string.err_private)
            has("confirm your age", "age-restricted", "inappropriate for some users") ->
                p(R.string.t_age, R.string.err_age)
            has("members-only", "Join this channel") -> p(R.string.t_members, R.string.err_members)
            has("not available in your country", "geo restrict", "geo-restrict") ->
                p(R.string.t_region, R.string.err_region)
            has("Premieres in", "live event will begin", "This live event", "is live") ->
                p(R.string.t_live, R.string.err_live)
            has("not a bot", "confirm you're not", "confirm you’re not") -> p(R.string.t_bot, R.string.err_bot)
            has("Video unavailable", "video is unavailable", "has been removed", "no longer available",
                "account associated with this video has been terminated", "does not exist") ->
                p(R.string.t_unavailable, R.string.err_unavailable)
            has("Unsupported URL", "is not a valid URL") && isYouTube(url) ->
                p(R.string.t_bad_link, R.string.err_bad_link)
            has("Unsupported URL", "is not a valid URL") || !isYouTube(url) ->
                p(R.string.t_not_youtube, R.string.err_not_youtube)
            has("HTTP Error 403", "Requested format is not available", "nsig", "Unable to extract",
                "Signature extraction failed", "Precondition check failed") ->
                p(R.string.t_outdated, R.string.err_outdated)
            else -> p(R.string.st_failed, R.string.err_unknown, shortReason(msg))
        }
    }

    /** Update button failures. */
    fun explainUpdate(ctx: Context, e: Throwable): Problem {
        // The library wraps network failures in a bare "failed to update youtube-dl", so ask Android.
        val offline = !isOnline(ctx) || generateSequence(e) { it.cause }.any { it is java.io.IOException }
        return if (offline) Problem(ctx.getString(R.string.st_update_failed), ctx.getString(R.string.err_update_offline))
        else Problem(ctx.getString(R.string.st_update_failed), ctx.getString(R.string.err_update_other))
    }

    fun isOnline(ctx: Context): Boolean {
        val cm = ctx.getSystemService(android.net.ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /** "ERROR: [youtube] abc: Some reason" → "Some reason", shortened. */
    private fun shortReason(msg: String): String {
        val line = msg.lines().lastOrNull { it.contains("ERROR") }?.substringAfter("ERROR: ")
            ?: msg.lines().firstOrNull { it.isNotBlank() }.orEmpty()
        return line.replace(Regex("""^\[[^\]]+\]\s*[\w-]*:\s*"""), "").trim().take(120)
    }
}
