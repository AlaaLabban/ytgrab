package com.alabban.ytgrab

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONObject
import java.io.File

enum class Format(val label: String) { VIDEO("Video (MP4)"), AUDIO("Audio (M4A)") }

data class SavedFile(val name: String, val uri: Uri, val sizeBytes: Long)

/** One choosable video resolution, backed by a single YouTube video-only format. */
data class Quality(
    val formatId: String,
    val res: Int,             // the SHORT side: 1080 for both 1920x1080 and a 1080x1920 Short
    val height: Int,          // the real pixel height, for yt-dlp's fallback selector
    val fps: Int,
    val codec: String,        // "H.264", "VP9", "AV1"
    val sizeBytes: Long,      // video + the M4A audio it will be merged with; 0 = unknown
    val hdr: Boolean = false, // only when YouTube offers nothing but HDR at this size
) {
    val isH264 get() = codec == "H.264"
    val name get() = "${res}p" + if (fps > 30) "$fps" else ""

    /** VP9 plays on practically every phone up to 1080p; AV1, HDR and 1440p+ need newer hardware. */
    val needsNewerPhone get() = codec == "AV1" || hdr || res >= 1440

    /** Plain-language name for people who don't think in pixels (a string resource). */
    val friendlyName get() = when {
        res >= 4320 -> R.string.q_8k
        res >= 2160 -> R.string.q_4k
        res >= 1440 -> R.string.q_2k
        res >= 1080 -> R.string.q_full_hd
        res >= 720 -> R.string.q_hd
        res >= 480 -> R.string.q_standard
        res >= 360 -> R.string.q_low
        else -> R.string.q_very_low
    }
}

data class VideoDetails(
    val id: String,
    val title: String,
    val channel: String,
    val thumbnailUrl: String?,
    val durationSec: Int,
    val audioBytes: Long,           // size of the M4A track; 0 = unknown
    val qualities: List<Quality>,   // highest first
    val infoFile: File,             // yt-dlp's JSON, reused so the download skips a second lookup
    val fetchedAt: Long = System.currentTimeMillis(),
)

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

    /**
     * Asks YouTube which formats exist, without downloading anything, and boils
     * them down to one entry per resolution.
     */
    fun fetchDetails(ctx: Context, url: String): VideoDetails {
        val request = YoutubeDLRequest(url).apply {
            addOption("--dump-single-json")
            addOption("--no-playlist")
            // A playlist or channel link must not make yt-dlp resolve every video in it.
            addOption("--flat-playlist")
            addOption("--no-warnings")
        }
        val json = YoutubeDL.getInstance().execute(request, PROCESS_ID).out
        val info = JSONObject(json)
        // Playlists and channels: one video per download, and say so up front, before
        // anything is fetched. (Audio mode used to download every item, keep the largest
        // file and silently delete the rest.)
        if (info.optString("_type") in setOf("playlist", "multi_video", "url", "url_transparent"))
            throw AppError(AppError.Kind.PLAYLIST)
        when (info.optString("live_status")) {
            "is_live", "is_upcoming" -> throw AppError(AppError.Kind.LIVE)
        }
        if (info.optBoolean("is_live")) throw AppError(AppError.Kind.LIVE)
        val infoFile = File(ctx.cacheDir, "info.json").apply { writeText(json) }
        return parseDetails(info, infoFile)
    }

    internal fun parseDetails(info: JSONObject, infoFile: File): VideoDetails {
        val duration = info.optDouble("duration", 0.0).toInt()
        val formats = info.optJSONArray("formats")
            ?: error("YouTube returned no formats for this video")

        fun sizeOf(f: JSONObject): Long {
            val exact = f.optLong("filesize", 0)
            if (exact > 0) return exact
            val approx = f.optLong("filesize_approx", 0)
            if (approx > 0) return approx
            val kbps = f.optDouble("tbr", 0.0)
            return if (kbps > 0 && duration > 0) (kbps * 125 * duration).toLong() else 0
        }

        val all = (0 until formats.length()).map { formats.getJSONObject(it) }

        // The M4A track every video choice is merged with.
        val audioBytes = all
            .filter { it.optString("vcodec") == "none" && it.optString("acodec").startsWith("mp4a") }
            .maxByOrNull { it.optDouble("tbr", 0.0) }
            ?.let(::sizeOf) ?: 0

        fun isHdr(f: JSONObject): Boolean {
            val range = f.optString("dynamic_range", "SDR")
            return range.isNotEmpty() && range != "SDR" && range != "null"
        }

        fun codecOf(vcodec: String) = when {
            vcodec.startsWith("avc1") -> "H.264"
            vcodec.startsWith("vp09") || vcodec.startsWith("vp9") -> "VP9"
            vcodec.startsWith("av01") -> "AV1"
            else -> vcodec.substringBefore('.').uppercase()
        }
        // Lower rank wins: H.264 plays on every phone, VP9 on most, AV1 only on recent ones.
        fun codecRank(c: String) = when (c) { "H.264" -> 0; "VP9" -> 1; "AV1" -> 2; else -> 3 }

        val videoOnly = all.filter {
            val v = it.optString("vcodec", "none")
            v != "none" && v.isNotEmpty() &&
                it.optString("acodec") == "none" &&
                it.optInt("height", 0) > 0 &&
                it.optString("protocol").startsWith("http")      // DASH over https, not HLS
        }

        // Name sizes by the short side, the way YouTube itself does: a vertical Short
        // (1080x1920) is "1080p", not "1920p · 2K".
        fun resOf(f: JSONObject): Int {
            val h = f.optInt("height", 0); val w = f.optInt("width", 0)
            return if (w > 0 && h > 0) minOf(w, h) else h
        }

        val qualities = videoOnly
            .groupBy { resOf(it) to (if (it.optDouble("fps", 0.0) > 30) 60 else 30) }
            .map { (_, group) ->
                // SDR first: HDR streams (VP9.2 / AV1 with PQ or HLG) look washed-out on
                // ordinary screens, are ~70 % bigger and many phones can't decode them.
                // Bitrate alone used to pick them, because HDR always has the higher one.
                val best = group.minWith(
                    compareBy<JSONObject> { if (isHdr(it)) 1 else 0 }
                        .thenBy { codecRank(codecOf(it.optString("vcodec"))) }
                        .thenByDescending { it.optDouble("tbr", 0.0) }
                )
                val video = sizeOf(best)
                Quality(
                    formatId = best.getString("format_id"),
                    res = resOf(best),
                    height = best.optInt("height"),
                    fps = best.optDouble("fps", 0.0).toInt(),
                    codec = codecOf(best.optString("vcodec")),
                    sizeBytes = if (video > 0) video + audioBytes else 0,
                    hdr = isHdr(best),
                )
            }
            .sortedWith(compareByDescending<Quality> { it.res }.thenByDescending { it.fps })
            .let { all ->
                // Below 720p, a VP9/AV1-only row (e.g. 480p60) next to a plain H.264 row of
                // the same size only adds a "needs a newer phone" option nobody wants.
                val h264Sizes = all.filter { it.isH264 }.map { it.res }.toSet()
                all.filterNot { !it.isH264 && it.res < 720 && it.res in h264Sizes }
            }

        if (qualities.isEmpty()) {
            // Typical for a stream that just ended: only live (HLS) formats exist for a while.
            if (info.optString("live_status") == "post_live") throw AppError(AppError.Kind.LIVE)
            throw AppError(AppError.Kind.NO_FORMATS)
        }
        return VideoDetails(
            id = info.optString("id"),
            title = info.optString("title", "video"),
            channel = info.optString("channel", info.optString("uploader", "")),
            thumbnailUrl = info.optString("thumbnail").takeIf { it.startsWith("http") },
            durationSec = duration,
            audioBytes = audioBytes,
            qualities = qualities,
            infoFile = infoFile,
        )
    }

    fun download(
        ctx: Context,
        url: String,
        format: Format,
        details: VideoDetails? = null,
        quality: Quality? = null,
        onProgress: (percent: Float, etaSeconds: Long, line: String) -> Unit,
    ): SavedFile {
        val dir = workDir(ctx)
        dir.listFiles()?.forEach { it.deleteRecursively() }   // leftovers from a run that died
        cancelled.set(false)
        checkSpace(dir, if (format == Format.AUDIO) details?.audioBytes ?: 0 else quality?.sizeBytes ?: 0)
        try {
            return downloadInto(ctx, dir, url, format, details, quality, onProgress)
        } catch (e: Exception) {
            // A failure on a nearly full phone usually surfaces as an ffmpeg
            // "Conversion failed!"; name the real cause.
            if (e !is YoutubeDL.CanceledException && e !is AppError && freeBytes(dir) < LOW_SPACE)
                throw AppError(AppError.Kind.NO_SPACE)
            throw e
        } finally {
            // Partial files are never left behind: they once left a test phone 100 % full.
            dir.listFiles()?.forEach { it.deleteRecursively() }
        }
    }

    private fun downloadInto(
        ctx: Context,
        dir: File,
        url: String,
        format: Format,
        details: VideoDetails?,
        quality: Quality?,
        onProgress: (percent: Float, etaSeconds: Long, line: String) -> Unit,
    ): SavedFile {

        // With the JSON from fetchDetails, yt-dlp skips the (slow) YouTube lookup. Its
        // stream URLs expire after about six hours, so older lookups are redone.
        val reuseInfo = details != null && details.infoFile.exists() &&
            System.currentTimeMillis() - details.fetchedAt < INFO_MAX_AGE_MS
        val request = (if (reuseInfo) YoutubeDLRequest(emptyList()) else YoutubeDLRequest(url)).apply {
            if (reuseInfo) addOption("--load-info-json", details!!.infoFile.absolutePath)
            addOption("--no-playlist")
            addOption("--no-mtime")
            addOption("--newline")
            // Machine-readable progress, one line per update. The library's own parser
            // breaks on "ETA Unknown" and on downloads longer than an hour.
            addOption("--progress-template",
                "download:$PROGRESS_TAG %(progress.downloaded_bytes)s %(progress.total_bytes)s " +
                    "%(progress.total_bytes_estimate)s %(info.format_id)s")
            addOption("--socket-timeout", "20")
            addOption("--retries", "10")
            addOption("--fragment-retries", "10")
            // The quality goes in the name ("1440p60"), so different copies of one video
            // don't collide; it is the same name the picker showed.
            val tag = when {
                format != Format.VIDEO -> ""
                quality != null -> " ${quality.name}"
                else -> " %(height)sp"
            }
            addOption("-o", "${dir.absolutePath}/%(title).150B [%(id)s]$tag.%(ext)s")
            when (format) {
                Format.VIDEO -> {
                    if (quality != null) {
                        // The exact format picked by the user, merged with M4A audio.
                        val id = quality.formatId
                        addOption("-f", "$id+ba[ext=m4a]/$id+ba/b[height<=${quality.height}]")
                    } else {
                        // No choice made: prefer H.264 (avc1), which every phone plays in
                        // hardware. Plain [ext=mp4] lets YouTube hand back AV1.
                        addOption("-f", "bv*[vcodec^=avc1]+ba[ext=m4a]/bv*[ext=mp4]+ba[ext=m4a]/b[ext=mp4]/bv*+ba/b")
                    }
                    addOption("--merge-output-format", "mp4")
                }
                Format.AUDIO -> {
                    addOption("-f", "ba[ext=m4a]/ba/b")
                    addOption("-x")
                    addOption("--audio-format", "m4a")
                    // Cover art, so music apps show the thumbnail instead of a blank square.
                    addOption("--embed-thumbnail")
                    addOption("--convert-thumbnails", "jpg")
                }
            }
            // Title, artist/channel, date and description, so music and video apps show
            // more than the file name and "Unknown artist".
            addOption("--embed-metadata")
        }

        // A dropped connection used to fail the download at once and lose everything.
        // Now: wait for the network to come back (up to 5 min), then run yt-dlp again;
        // it resumes the .part files left in the work folder instead of starting over.
        val expected = if (format == Format.AUDIO) details?.audioBytes ?: 0 else quality?.sizeBytes ?: 0
        val tracker = ProgressTracker(expected)
        // yt-dlp reports ~50 times a second; redrawing that often keeps the screen busy
        // and wastes battery, so pass on at most 4 updates a second.
        var lastEmit = 0L
        val relay: (Float, Long, String) -> Unit = { _, _, line ->
            when {
                line.startsWith(PROGRESS_TAG) -> tracker.parse(line)?.let { (pct, eta) ->
                    val now = System.currentTimeMillis()
                    if (now - lastEmit >= 250) { lastEmit = now; onProgress(pct, eta, DOWNLOADING) }
                }
                FINISHING_STEPS.any { line.startsWith(it) } -> onProgress(-1f, -1, FINISHING)
            }
        }
        var attempt = 0
        while (true) {
            try {
                YoutubeDL.getInstance().execute(request, PROCESS_ID, relay)
                break
            } catch (e: Exception) {
                if (cancelled.get() || e is YoutubeDL.CanceledException) throw e
                if (++attempt > MAX_NETWORK_RETRIES || !looksLikeNetwork(ctx, e)) throw e
                onProgress(-1f, -1, WAITING_FOR_NETWORK)
                if (!waitForNetwork(ctx)) throw e
            }
        }

        val produced = dir.listFiles()
            ?.filter { it.isFile && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") }
            ?.maxByOrNull { it.length() }
            ?: error("yt-dlp finished but produced no file")

        onProgress(0f, -1, SAVING)
        return publish(ctx, produced, format) { pct -> onProgress(pct, -1, SAVING) }
    }

    /**
     * One percentage for the whole job. A video download is two tracks (video, then
     * audio); reporting each on its own made the bar run to 100 % and start again.
     */
    private class ProgressTracker(private val expectedTotal: Long) {
        private val done = LinkedHashMap<String, Long>()
        private val total = LinkedHashMap<String, Long>()
        private var lastBytes = 0L
        private var lastTime = 0L
        private var speed = 0.0   // bytes/s, smoothed

        /** "<tag> downloaded total estimate format_id" → (percent, eta seconds) */
        fun parse(line: String): Pair<Float, Long>? {
            val t = line.removePrefix(PROGRESS_TAG).trim().split(" ")
            if (t.size < 4) return null
            val id = t[3]
            val got = t[0].toDoubleOrNull()?.toLong() ?: return null
            val size = t[1].toDoubleOrNull()?.toLong() ?: t[2].toDoubleOrNull()?.toLong() ?: 0L
            done[id] = got
            if (size > 0) total[id] = size
            val sumDone = done.values.sum()
            val denom = maxOf(expectedTotal, total.values.sum(), sumDone + 1)
            val now = System.currentTimeMillis()
            if (lastTime > 0 && now > lastTime && sumDone >= lastBytes) {
                val instant = (sumDone - lastBytes) * 1000.0 / (now - lastTime)
                speed = if (speed == 0.0) instant else speed * 0.8 + instant * 0.2
            }
            lastBytes = sumDone; lastTime = now
            val eta = if (speed > 1) ((denom - sumDone) / speed).toLong() else -1
            return (sumDone * 100f / denom).coerceIn(0f, 99.9f) to eta
        }
    }

    private const val LOW_SPACE = 100L shl 20
    private const val INFO_MAX_AGE_MS = 3L * 60 * 60 * 1000
    private const val MAX_NETWORK_RETRIES = 3
    /** Stage markers sent through the progress callback's text argument. */
    const val WAITING_FOR_NETWORK = "[ytgrab] waiting for network"
    const val DOWNLOADING = "[ytgrab] downloading"
    const val FINISHING = "[ytgrab] finishing"
    const val SAVING = "[ytgrab] saving"
    private const val PROGRESS_TAG = "[ytg-progress]"
    private val FINISHING_STEPS = listOf("[Merger]", "[ExtractAudio]", "[FixupM4a]", "[FixupM3u8]",
        "[Metadata]", "[EmbedThumbnail]", "[VideoRemuxer]", "[ThumbnailsConvertor]")

    /** Shared by the screen and the notification. */
    fun progressText(ctx: Context, percent: Float, eta: Long, stage: String): String = when (stage) {
        WAITING_FOR_NETWORK -> ctx.getString(R.string.st_waiting_network)
        FINISHING -> ctx.getString(R.string.st_finishing)
        SAVING -> ctx.getString(R.string.st_saving, percent.toInt())
        DOWNLOADING -> if (percent < 0) ctx.getString(R.string.st_waiting) else {
            val left = when {
                eta >= 3600 -> ctx.getString(R.string.eta_hours, eta / 3600, eta / 60 % 60)
                eta >= 60 -> ctx.getString(R.string.eta_minutes, (eta + 30) / 60)
                eta > 0 -> ctx.getString(R.string.eta_seconds, eta)
                else -> ""
            }
            "${percent.toInt()}%" + if (left.isNotEmpty()) " · $left" else ""
        }
        else -> ctx.getString(R.string.st_waiting)
    }

    private fun looksLikeNetwork(ctx: Context, e: Exception): Boolean =
        !Errors.isOnline(ctx) || Errors.explain(ctx, e, "https://youtu.be/x").title == ctx.getString(R.string.t_offline) ||
            e.message.isNullOrBlank()

    /** Polls every 2 s for up to 5 min; false if it gave up or the user cancelled. */
    private fun waitForNetwork(ctx: Context): Boolean {
        val deadline = System.currentTimeMillis() + 5 * 60 * 1000
        Thread.sleep(2000)
        while (System.currentTimeMillis() < deadline) {
            if (cancelled.get()) throw YoutubeDL.CanceledException()
            if (Errors.isOnline(ctx)) { Thread.sleep(1500); return true }
            Thread.sleep(2000)
        }
        return false
    }

    private fun freeBytes(dir: File) = runCatching { android.os.StatFs(dir.path).availableBytes }.getOrDefault(Long.MAX_VALUE)

    /**
     * Saving needs about twice the file: yt-dlp's copy in the app folder plus the
     * copy in Downloads. Refuse up front rather than fail at 99 %.
     */
    private fun checkSpace(dir: File, estimate: Long) {
        if (estimate <= 0) return
        val needed = estimate * 2 + (64L shl 20)
        val free = freeBytes(dir)
        if (free < needed) throw AppError(AppError.Kind.NO_SPACE, listOf(needed, free))
    }

    /**
     * A copy of this video at this quality already in Download/YTGrab, if any.
     * Matched by the "[id] 1080p.mp4" end of the name, which every download carries.
     */
    fun findExisting(ctx: Context, details: VideoDetails, format: Format, quality: Quality?): SavedFile? {
        if (details.id.isBlank()) return null
        val suffix = "[${details.id}]" +
            (if (format == Format.VIDEO && quality != null) " ${quality.name}" else "") +
            (if (format == Format.VIDEO) ".mp4" else ".m4a")
        // "_" and "%" are LIKE wildcards, and video IDs can contain "_".
        val escaped = suffix.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
        val cols = arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.DISPLAY_NAME, MediaStore.Downloads.SIZE)
        return runCatching {
            ctx.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI, cols,
                "${MediaStore.Downloads.DISPLAY_NAME} LIKE ? ESCAPE '\\' AND ${MediaStore.Downloads.RELATIVE_PATH} LIKE ?",
                arrayOf("%$escaped", "${Environment.DIRECTORY_DOWNLOADS}/$PUBLIC_SUBDIR%"), null,
            )?.use { c ->
                if (!c.moveToFirst()) null else SavedFile(
                    c.getString(1),
                    android.content.ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(0)),
                    c.getLong(2),
                )
            }
        }.getOrNull()
    }

    /** Deletes partial files left by a run that never finished. */
    fun clearWork(ctx: Context) {
        workDir(ctx).listFiles()?.forEach { it.deleteRecursively() }
    }

    private val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)

    fun cancel() {
        cancelled.set(true)
        YoutubeDL.getInstance().destroyProcessById(PROCESS_ID)
    }

    private fun publish(ctx: Context, file: File, format: Format, onSaved: (Float) -> Unit): SavedFile {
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
                file.inputStream().use { input ->
                    val buf = ByteArray(1 shl 20)
                    val size = file.length().coerceAtLeast(1)
                    var copied = 0L
                    var lastReport = 0L
                    while (true) {
                        // Cancel used to do nothing once yt-dlp had finished.
                        if (cancelled.get()) throw YoutubeDL.CanceledException()
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        copied += n
                        val now = System.currentTimeMillis()
                        if (now - lastReport > 300) { lastReport = now; onSaved(copied * 100f / size) }
                    }
                }
            }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
        // Android renames on a clash ("… (1).mp4"); show the name it actually used.
        val savedName = runCatching {
            resolver.query(uri, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull() ?: file.name
        return SavedFile(savedName, uri, file.length())
    }

    /** The library only records a version after an in-app update; null means the built-in one. */
    fun engineVersion(ctx: Context): String? = YoutubeDL.getInstance().version(ctx)

    /** Pulls the newest stable yt-dlp from GitHub — the fix when YouTube changes something. */
    fun updateEngine(ctx: Context): YoutubeDL.UpdateStatus? {
        // The library's own release check has no network timeout and can hang on a bad
        // connection, so ask GitHub first with 10 s timeouts and skip it when current.
        val latest = latestRelease() ?: throw java.io.IOException("could not reach GitHub")
        if (latest == engineVersion(ctx)) return YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE
        return YoutubeDL.getInstance().updateYoutubeDL(ctx, YoutubeDL.UpdateChannel.STABLE)
    }

    private fun latestRelease(): String? = runCatching {
        val c = java.net.URL(YoutubeDL.UpdateChannel.STABLE.apiUrl).openConnection() as java.net.HttpURLConnection
        c.connectTimeout = 10_000
        c.readTimeout = 10_000
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.inputStream.use { JSONObject(it.bufferedReader().readText()).optString("tag_name") }
            .takeIf { it.isNotBlank() }
    }.getOrNull()

    /**
     * Pulls a link out of pasted or shared text and tidies it:
     * "Check this (youtube.com/watch?v=abc)" → "https://youtube.com/watch?v=abc".
     * YouTube links are found even without "https://"; the scheme and host are
     * lower-cased ("HTTPS://YOUTU.BE/…" used to be rejected) but the path is left
     * alone, because video IDs are case-sensitive.
     */
    fun extractUrl(text: String?): String? {
        if (text.isNullOrBlank()) return null
        val youtube = Regex("""(?i)(?:https?://)?(?:[a-z0-9-]+\.)*(?:youtube\.com|youtu\.be|youtube-nocookie\.com)/\S+""")
            .find(text)?.value
        var url = youtube ?: Regex("""(?i)https?://\S+""").find(text)?.value ?: return null
        url = url.trimEnd('.', ',', ';', '!', '"', '\'', ']', '>')
        if (url.endsWith(")") && !url.contains("(")) url = url.dropLast(1)
        if (!Regex("(?i)^https?://").containsMatchIn(url)) url = "https://$url"
        val parts = Regex("(?i)^(https?)://([^/?#]+)(.*)$").find(url) ?: return url
        return parts.groupValues[1].lowercase() + "://" + parts.groupValues[2].lowercase() + parts.groupValues[3]
    }
}
