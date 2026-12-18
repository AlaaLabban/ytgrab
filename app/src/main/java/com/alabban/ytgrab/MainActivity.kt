package com.alabban.ytgrab

import android.content.ClipboardManager
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Bundle
import android.text.format.Formatter
import android.view.View
import android.view.inputmethod.EditorInfo
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnNextLayout
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.alabban.ytgrab.databinding.ActivityMainBinding
import com.alabban.ytgrab.databinding.ItemQualityBinding
import com.alabban.ytgrab.databinding.SheetQualityBinding
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URL

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private val app get() = application as App

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        // Keep content clear of the status and navigation bars (edge-to-edge on Android 15).
        ViewCompat.setOnApplyWindowInsetsListener(b.root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.updatePadding(top = bars.top, bottom = bars.bottom)
            insets
        }

        handleShare(intent)

        b.urlLayout.setEndIconOnClickListener { pasteFromClipboard() }
        b.urlInput.setOnEditorActionListener { _, id, _ ->
            if (id == EditorInfo.IME_ACTION_GO) { startDownload(); true } else false
        }
        b.downloadButton.setOnClickListener { startDownload() }
        b.cancelButton.setOnClickListener { cancelCurrent() }
        b.updateButton.setOnClickListener { updateEngine() }
        b.openButton.setOnClickListener { openLast() }
        b.shareButton.setOnClickListener { shareLast() }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                Session.stateFlow.collect(::render)
            }
        }

        if (Session.state.value is UiState.Starting) {
            lifecycleScope.launch {
                val result = app.engineReady.await()
                val leftover = withContext(Dispatchers.IO) {
                    Interrupted.takeLeftover(applicationContext)?.also { Downloader.clearWork(applicationContext) }
                }
                Session.state.value = result.fold(
                    onSuccess = {
                        if (leftover != null) UiState.Failed(getString(R.string.st_interrupted),
                            getString(R.string.st_interrupted_detail, leftover))
                        else UiState.Idle
                    },
                    onFailure = { UiState.Failed(getString(R.string.st_failed), "The downloader could not start: ${it.message}") },
                )
                showVersion()
            }
        } else {
            lifecycleScope.launch { showVersion() }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    private fun handleShare(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND) {
            Downloader.extractUrl(intent.getStringExtra(Intent.EXTRA_TEXT))
                ?.let { b.urlInput.setText(it) }
        }
    }

    private fun pasteFromClipboard() {
        val clip = getSystemService(ClipboardManager::class.java).primaryClip
        val text = clip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        b.urlInput.setText(Downloader.extractUrl(text) ?: text)
        b.urlLayout.error = null
    }

    private fun selectedFormat() =
        if (b.formatGroup.checkedButtonId == R.id.formatAudio) Format.AUDIO else Format.VIDEO

    // ---- Download flow ----------------------------------------------------

    private fun startDownload() {
        val url = Downloader.extractUrl(b.urlInput.text?.toString())
        if (url == null) {
            b.urlLayout.error = getString(R.string.link_missing)
            // Don't leave the previous attempt's error card up next to the new message.
            if (Session.state.value is UiState.Failed || Session.state.value is UiState.Done) Session.state.value = UiState.Idle
            return
        }
        b.urlLayout.error = null
        askNotificationPermissionOnce()
        lookUpThenDownload(url, selectedFormat())
    }

    /**
     * Every download starts with a lookup: it rejects playlists, channels and live
     * streams before anything is fetched, and its result is reused by the download.
     * Video then asks for a quality; audio starts straight away.
     */
    private fun lookUpThenDownload(url: String, format: Format) {
        Session.state.value = UiState.Fetching
        lifecycleScope.launch {
            val details = try {
                withContext(Dispatchers.IO) { Downloader.fetchDetails(applicationContext, url) }
            } catch (e: YoutubeDL.CanceledException) {
                Session.state.value = UiState.Failed(getString(R.string.st_cancelled), ""); return@launch
            } catch (e: Exception) {
                val p = Errors.explain(this@MainActivity, e, url)
                Session.state.value = UiState.Failed(p.title, p.message); return@launch
            }
            Session.state.value = UiState.Idle
            when (format) {
                Format.VIDEO -> showQualitySheet(url, details)
                Format.AUDIO -> runDownload(url, Format.AUDIO, details)
            }
        }
    }

    private fun showQualitySheet(url: String, details: VideoDetails) {
        val dialog = BottomSheetDialog(this)
        val sheet = SheetQualityBinding.inflate(layoutInflater)
        dialog.setContentView(sheet.root)
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true

        // In landscape a full-width 16:9 thumbnail filled the whole sheet and pushed every
        // quality below the fold; keep it a strip there.
        if (resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) {
            sheet.thumbnail.adjustViewBounds = false
            sheet.thumbnail.layoutParams.height = (110 * resources.displayMetrics.density).toInt()
        }
        sheet.videoTitle.text = details.title
        sheet.videoMeta.text = listOf(details.channel, formatDuration(details.durationSec))
            .filter { it.isNotBlank() }.joinToString("  ·  ")

        details.thumbnailUrl?.let { thumb ->
            lifecycleScope.launch {
                val bmp = withContext(Dispatchers.IO) {
                    runCatching {
                        val c = URL(thumb).openConnection().apply { connectTimeout = 10_000; readTimeout = 10_000 }
                        c.getInputStream().use(BitmapFactory::decodeStream)
                    }.getOrNull()
                }
                if (bmp != null) sheet.thumbnail.setImageBitmap(bmp)
                else sheet.thumbnail.visibility = View.GONE
            }
        } ?: run { sheet.thumbnail.visibility = View.GONE }

        // The highest H.264 option is the safe default: it plays on every phone.
        val recommended = details.qualities.firstOrNull { it.isH264 }
        for (q in details.qualities) {
            val row = ItemQualityBinding.inflate(layoutInflater, sheet.qualityList, false)
            row.resolution.text = q.name
            row.badge.visibility = if (q == recommended) View.VISIBLE else View.GONE
            row.detail.text = buildString {
                append(getString(q.friendlyName))
                if (q.fps > 30) append(" · ").append(getString(R.string.q_smooth, q.fps))
                if (q.hdr) append(" · HDR")
                if (q.needsNewerPhone) append(" · ").append(getString(R.string.q_newer_phone))
            }
            row.size.text = if (q.sizeBytes > 0) Formatter.formatShortFileSize(this, q.sizeBytes) else ""
            if (q == recommended) {
                row.root.strokeColor = getColor(R.color.brand)
                row.root.strokeWidth = resources.getDimensionPixelSize(R.dimen.selected_stroke)
            }
            row.root.setOnClickListener {
                dialog.dismiss()
                runDownload(url, Format.VIDEO, details, q)
            }
            sheet.qualityList.addView(row.root)
        }
        dialog.show()
    }

    private fun formatDuration(sec: Int) = when {
        sec <= 0 -> ""
        sec >= 3600 -> "%d:%02d:%02d".format(sec / 3600, sec / 60 % 60, sec % 60)
        else -> "%d:%02d".format(sec / 60, sec % 60)
    }

    /**
     * Downloading the same video twice used to save "… (1).m4a" without a word.
     * Now an existing copy is offered first.
     */
    private fun runDownload(url: String, format: Format, details: VideoDetails? = null, quality: Quality? = null) {
        if (details == null) return startService(url, format, null, quality)
        lifecycleScope.launch {
            val existing = withContext(Dispatchers.IO) { Downloader.findExisting(applicationContext, details, format, quality) }
            if (existing == null) return@launch startService(url, format, details, quality)
            MaterialAlertDialogBuilder(this@MainActivity)
                .setTitle(R.string.dup_title)
                .setMessage(getString(R.string.dup_message, existing.name))
                .setPositiveButton(R.string.dup_open) { _, _ -> lastSaved = existing; openLast() }
                .setNegativeButton(R.string.dup_again) { _, _ -> startService(url, format, details, quality) }
                .setNeutralButton(R.string.cancel, null)
                .show()
        }
    }

    private fun startService(url: String, format: Format, details: VideoDetails?, quality: Quality?) {
        val what = quality?.name ?: getString(if (format == Format.AUDIO) R.string.what_audio else R.string.what_video)
        Session.state.value = UiState.Working(what, 0f, -1, "")
        // The download runs in a foreground service so Android keeps it alive when the
        // user leaves the app or locks the screen.
        DownloadService.start(this, DownloadJob(url, format, details, quality, what))
    }

    private fun cancelCurrent() {
        if (Session.state.value is UiState.Working) DownloadService.cancel(this) else Downloader.cancel()
    }

    /** Android 13+ hides the progress notification unless the user allows notifications. Asked once. */
    private val notifPermission =
        registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) {}

    private fun askNotificationPermissionOnce() {
        if (android.os.Build.VERSION.SDK_INT < 33) return
        val prefs = getSharedPreferences("ytgrab", MODE_PRIVATE)
        if (prefs.getBoolean("askedNotif", false)) return
        prefs.edit().putBoolean("askedNotif", true).apply()
        if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            notifPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun updateEngine() {
        Session.state.value = UiState.Updating(false, getString(R.string.st_updating))
        app.scope.launch(Dispatchers.IO) {
            Session.state.value = try {
                when (Downloader.updateEngine(applicationContext)) {
                    YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE -> UiState.Updating(true, getString(R.string.st_up_to_date))
                    else -> UiState.Updating(true, getString(R.string.st_updated))
                }
            } catch (e: Exception) {
                Errors.explainUpdate(applicationContext, e).let { UiState.Failed(it.title, it.message) }
            }
            withContext(Dispatchers.Main) { showVersion() }
        }
    }

    private suspend fun showVersion() {
        val v = withContext(Dispatchers.IO) {
            runCatching { Downloader.engineVersion(applicationContext) }.getOrNull()
        }
        b.versionText.text = if (v != null) getString(R.string.engine_version, v) else getString(R.string.engine_builtin)
    }

    // ---- Finished file ----------------------------------------------------

    private var lastSaved: SavedFile? = null

    private fun openLast() {
        val file = lastSaved ?: return
        val type = contentResolver.getType(file.uri) ?: "*/*"
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(file.uri, type)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { startActivity(Intent.createChooser(view, file.name)) }
    }

    private fun shareLast() {
        val file = lastSaved ?: return
        val send = Intent(Intent.ACTION_SEND)
            .setType(contentResolver.getType(file.uri) ?: "*/*")
            .putExtra(Intent.EXTRA_STREAM, file.uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { startActivity(Intent.createChooser(send, file.name)) }
    }

    // ---- Rendering ----------------------------------------------------------

    private var lastRendered: Class<*>? = null

    private fun render(state: UiState) {
        // In landscape and on small phones the status card sits below the fold; bring it
        // into view whenever a download starts, finishes or fails (not on every tick).
        if (state !is UiState.Idle && state.javaClass != lastRendered) {
            // After the next layout, so buttons that just appeared (Play, Share) are included.
            b.statusCard.doOnNextLayout {
                b.statusCard.requestRectangleOnScreen(
                    android.graphics.Rect(0, 0, b.statusCard.width, b.statusCard.height), false)
            }
            b.statusCard.requestLayout()
        }
        lastRendered = state.javaClass

        val busy = state is UiState.Working || state is UiState.Starting || state is UiState.Fetching ||
            (state is UiState.Updating && !state.done)
        b.downloadButton.isEnabled = !busy
        b.updateButton.isEnabled = !busy
        b.statusCard.visibility = if (state is UiState.Idle) View.GONE else View.VISIBLE
        b.tipText.visibility = if (state is UiState.Idle || state is UiState.Starting) View.VISIBLE else View.GONE

        b.cancelButton.visibility = if (state is UiState.Working || state is UiState.Fetching) View.VISIBLE else View.GONE
        b.openButton.visibility = if (state is UiState.Done) View.VISIBLE else View.GONE
        b.shareButton.visibility = if (state is UiState.Done) View.VISIBLE else View.GONE
        b.progress.visibility = if (busy) View.VISIBLE else View.GONE
        b.statusIcon.visibility = View.GONE
        b.statusText.visibility = View.VISIBLE

        when (state) {
            UiState.Starting -> setStatus(getString(R.string.st_starting), getString(R.string.st_starting_detail))
            UiState.Idle -> Unit
            UiState.Fetching -> setStatus(getString(R.string.st_fetching), getString(R.string.st_fetching_detail))
            is UiState.Working -> {
                val title = getString(R.string.st_downloading, state.what)
                val determinate = state.percent >= 0 &&
                    (state.line == Downloader.DOWNLOADING || state.line == Downloader.SAVING)
                if (determinate) {
                    b.progress.isIndeterminate = false
                    b.progress.setProgressCompat(state.percent.toInt(), true)
                }
                setStatus(title, Downloader.progressText(this, state.percent, state.eta, state.line),
                    indeterminate = !determinate)
            }
            is UiState.Done -> {
                lastSaved = state.file
                setStatus(
                    getString(R.string.st_done),
                    getString(R.string.st_done_detail, state.file.name,
                        Formatter.formatShortFileSize(this, state.file.sizeBytes)),
                )
                showIcon(R.drawable.ic_done, R.color.success)
            }
            is UiState.Failed -> {
                setStatus(state.title, state.message)
                if (state.message.isBlank()) b.statusText.visibility = View.GONE
                showIcon(R.drawable.ic_error, R.color.brand)
            }
            is UiState.Updating -> {
                setStatus(state.title, "")
                b.statusText.visibility = View.GONE
                if (state.done) showIcon(R.drawable.ic_done, R.color.success)
            }
        }
    }

    private fun setStatus(title: String, detail: String, indeterminate: Boolean = true) {
        b.statusTitle.text = title
        b.statusText.text = detail
        if (indeterminate && b.progress.visibility == View.VISIBLE) b.progress.isIndeterminate = true
    }

    private fun showIcon(res: Int, color: Int) {
        b.statusIcon.setImageResource(res)
        b.statusIcon.setColorFilter(getColor(color))
        b.statusIcon.visibility = View.VISIBLE
    }
}
