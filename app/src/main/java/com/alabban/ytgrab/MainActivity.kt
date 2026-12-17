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
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.alabban.ytgrab.databinding.ActivityMainBinding
import com.alabban.ytgrab.databinding.ItemQualityBinding
import com.alabban.ytgrab.databinding.SheetQualityBinding
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URL

sealed interface UiState {
    data object Starting : UiState
    data object Idle : UiState
    data object Fetching : UiState
    data class Working(val what: String, val percent: Float, val eta: Long, val line: String) : UiState
    data class Done(val file: SavedFile) : UiState
    data class Failed(val title: String, val message: String) : UiState
    data class Updating(val done: Boolean, val title: String) : UiState
}

/** Lives outside the Activity so a running download survives the screen being rebuilt. */
object Session {
    val state = MutableStateFlow<UiState>(UiState.Starting)
    val stateFlow: StateFlow<UiState> = state
}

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
        b.cancelButton.setOnClickListener { Downloader.cancel() }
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
                Session.state.value = result.fold(
                    onSuccess = { UiState.Idle },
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
            return
        }
        b.urlLayout.error = null
        when (selectedFormat()) {
            Format.AUDIO -> runDownload(url, Format.AUDIO)
            Format.VIDEO -> pickQualityThenDownload(url)
        }
    }

    /** Looks up the resolutions this video offers and lets the user choose one. */
    private fun pickQualityThenDownload(url: String) {
        Session.state.value = UiState.Fetching
        lifecycleScope.launch {
            val details = try {
                withContext(Dispatchers.IO) { Downloader.fetchDetails(applicationContext, url) }
            } catch (e: YoutubeDL.CanceledException) {
                Session.state.value = UiState.Failed(getString(R.string.st_cancelled), ""); return@launch
            } catch (e: Exception) {
                Session.state.value = UiState.Failed(getString(R.string.st_failed), friendlyError(e)); return@launch
            }
            Session.state.value = UiState.Idle
            showQualitySheet(url, details)
        }
    }

    private fun showQualitySheet(url: String, details: VideoDetails) {
        val dialog = BottomSheetDialog(this)
        val sheet = SheetQualityBinding.inflate(layoutInflater)
        dialog.setContentView(sheet.root)
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true

        sheet.videoTitle.text = details.title
        sheet.videoMeta.text = listOf(details.channel, formatDuration(details.durationSec))
            .filter { it.isNotBlank() }.joinToString("  ·  ")

        details.thumbnailUrl?.let { thumb ->
            lifecycleScope.launch {
                val bmp = withContext(Dispatchers.IO) {
                    runCatching { URL(thumb).openStream().use(BitmapFactory::decodeStream) }.getOrNull()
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
                append(q.friendlyName)
                if (q.fps > 30) append(" · smooth ${q.fps} fps")
                if (!q.isH264) append(" · needs a newer phone")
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

    private fun runDownload(url: String, format: Format, details: VideoDetails? = null, quality: Quality? = null) {
        val what = quality?.name ?: if (format == Format.AUDIO) "audio" else "video"
        Session.state.value = UiState.Working(what, 0f, -1, "")
        app.scope.launch(Dispatchers.IO) {
            Session.state.value = try {
                val saved = Downloader.download(applicationContext, url, format, details, quality) { pct, eta, line ->
                    Session.state.value = UiState.Working(what, pct, eta, line)
                }
                UiState.Done(saved)
            } catch (e: YoutubeDL.CanceledException) {
                UiState.Failed(getString(R.string.st_cancelled), "")
            } catch (e: Exception) {
                UiState.Failed(getString(R.string.st_failed), friendlyError(e))
            }
        }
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
                UiState.Failed(getString(R.string.st_update_failed), e.message.orEmpty())
            }
            withContext(Dispatchers.Main) { showVersion() }
        }
    }

    private suspend fun showVersion() {
        val v = withContext(Dispatchers.IO) {
            runCatching { Downloader.engineVersion(applicationContext) }.getOrNull()
        }
        b.versionText.text = getString(R.string.engine_version, v ?: getString(R.string.engine_bundled))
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

    private fun render(state: UiState) {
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
                when {
                    state.percent > 0f -> {
                        b.progress.isIndeterminate = false
                        b.progress.setProgressCompat(state.percent.toInt(), true)
                        val eta = when {
                            state.eta >= 60 -> " · about ${state.eta / 60} min left"
                            state.eta > 0 -> " · ${state.eta} s left"
                            else -> ""
                        }
                        setStatus(title, "${state.percent.toInt()}%$eta", indeterminate = false)
                    }
                    state.line.contains("Merger") || state.line.contains("ExtractAudio") ->
                        setStatus(title, getString(R.string.st_finishing))
                    else -> setStatus(title, getString(R.string.st_waiting))
                }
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

    private fun isYouTube(url: String?): Boolean {
        val host = runCatching { android.net.Uri.parse(Downloader.extractUrl(url)).host }.getOrNull() ?: return false
        return host == "youtu.be" || host == "youtube.com" || host.endsWith(".youtube.com")
    }

    private fun friendlyError(e: Exception): String {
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
            !isYouTube(b.urlInput.text?.toString()) ->
                "That doesn't look like a YouTube video link."
            else -> err ?: msg.lines().firstOrNull().orEmpty()
        }
        return plain.take(240) + "\n\n" + getString(R.string.hint_try_update)
    }
}
