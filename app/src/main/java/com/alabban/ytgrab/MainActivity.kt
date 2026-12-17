package com.alabban.ytgrab

import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.text.format.Formatter
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.alabban.ytgrab.databinding.ActivityMainBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface UiState {
    data object Starting : UiState
    data object Idle : UiState
    data object Fetching : UiState
    data class Working(val percent: Float, val eta: Long, val message: String) : UiState
    data class Done(val file: SavedFile) : UiState
    data class Failed(val message: String) : UiState
    data class Updating(val message: String) : UiState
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

        handleShare(intent)

        b.pasteButton.setOnClickListener {
            val clip = getSystemService(ClipboardManager::class.java).primaryClip
            val text = clip?.getItemAt(0)?.coerceToText(this)?.toString()
            b.urlInput.setText(Downloader.extractUrl(text) ?: text.orEmpty())
        }
        b.downloadButton.setOnClickListener { startDownload() }
        b.cancelButton.setOnClickListener { Downloader.cancel() }
        b.updateButton.setOnClickListener { updateEngine() }
        b.openButton.setOnClickListener { openLast() }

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
                    onFailure = { UiState.Failed("Engine failed to start: ${it.message}") },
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

    private fun selectedFormat() =
        if (b.formatGroup.checkedButtonId == R.id.formatAudio) Format.AUDIO else Format.VIDEO

    private fun startDownload() {
        val url = Downloader.extractUrl(b.urlInput.text?.toString())
        if (url == null) {
            b.urlLayout.error = "Paste a YouTube link first"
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
                Session.state.value = UiState.Failed("Cancelled"); return@launch
            } catch (e: Exception) {
                Session.state.value = UiState.Failed(friendlyError(e)); return@launch
            }
            Session.state.value = UiState.Idle
            showQualityDialog(url, details)
        }
    }

    private fun showQualityDialog(url: String, details: VideoDetails) {
        // The highest H.264 option is the safe default: it plays on every phone.
        val recommended = details.qualities.firstOrNull { it.isH264 }
        val labels = details.qualities.map { q ->
            buildString {
                append(q.name).append("  ·  ").append(q.codec)
                if (q.sizeBytes > 0) append("  ·  ~").append(Formatter.formatShortFileSize(this@MainActivity, q.sizeBytes))
                if (q == recommended) append("\n★ Recommended — plays on any phone")
                else if (!q.isH264) append("\nMay not play smoothly on older phones")
            }
        }.toTypedArray()

        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.choose_quality, details.title.take(80), formatDuration(details.durationSec)))
            .setItems(labels) { _, which -> runDownload(url, Format.VIDEO, details, details.qualities[which]) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun formatDuration(sec: Int) =
        if (sec >= 3600) "%d:%02d:%02d".format(sec / 3600, sec / 60 % 60, sec % 60)
        else "%d:%02d".format(sec / 60, sec % 60)

    private fun runDownload(url: String, format: Format, details: VideoDetails? = null, quality: Quality? = null) {
        Session.state.value = UiState.Working(0f, -1, quality?.let { "Starting ${it.name}…" } ?: "Starting…")
        app.scope.launch(Dispatchers.IO) {
            Session.state.value = try {
                val saved = Downloader.download(applicationContext, url, format, details, quality) { pct, eta, line ->
                    Session.state.value = UiState.Working(pct, eta, line)
                }
                UiState.Done(saved)
            } catch (e: YoutubeDL.CanceledException) {
                UiState.Failed("Cancelled")
            } catch (e: Exception) {
                UiState.Failed(friendlyError(e))
            }
        }
    }

    private fun updateEngine() {
        Session.state.value = UiState.Updating("Checking GitHub for a newer yt-dlp…")
        app.scope.launch(Dispatchers.IO) {
            Session.state.value = try {
                when (Downloader.updateEngine(applicationContext)) {
                    YoutubeDL.UpdateStatus.DONE -> UiState.Updating("Updated ✓")
                    YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE -> UiState.Updating("Already up to date ✓")
                    null -> UiState.Updating("Update check returned nothing")
                }
            } catch (e: Exception) {
                UiState.Failed("Update failed: ${e.message}")
            }
            withContext(Dispatchers.Main) { showVersion() }
        }
    }

    private suspend fun showVersion() {
        val v = withContext(Dispatchers.IO) {
            runCatching { Downloader.engineVersion(applicationContext) }.getOrDefault("not ready")
        }
        b.versionText.text = getString(R.string.engine_version, v)
    }

    private var lastSaved: SavedFile? = null

    private fun openLast() {
        val file = lastSaved ?: return
        val type = contentResolver.getType(file.uri) ?: "*/*"
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(file.uri, type)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { startActivity(Intent.createChooser(view, file.name)) }
    }

    private fun render(state: UiState) {
        val busy = state is UiState.Working || state is UiState.Starting || state is UiState.Fetching
        b.downloadButton.isEnabled = !busy
        b.updateButton.isEnabled = !busy && state !is UiState.Updating
        b.cancelButton.visibility =
            if (state is UiState.Working || state is UiState.Fetching) View.VISIBLE else View.GONE
        b.progress.visibility = if (busy || (state is UiState.Updating && state.message.endsWith("…"))) View.VISIBLE else View.GONE
        b.openButton.visibility = if (state is UiState.Done) View.VISIBLE else View.GONE

        when (state) {
            UiState.Starting -> {
                b.progress.isIndeterminate = true
                b.statusText.text = getString(R.string.status_starting)
            }
            UiState.Idle -> b.statusText.text = getString(R.string.status_idle)
            UiState.Fetching -> {
                b.progress.isIndeterminate = true
                b.statusText.text = getString(R.string.status_fetching)
            }
            is UiState.Working -> {
                if (state.percent > 0f) {
                    b.progress.isIndeterminate = false
                    b.progress.setProgressCompat(state.percent.toInt(), true)
                    val eta = if (state.eta > 0) " · ${state.eta}s left" else ""
                    b.statusText.text = "Downloading ${"%.1f".format(state.percent)}%$eta"
                } else {
                    b.progress.isIndeterminate = true
                    b.statusText.text = when {
                        state.message.contains("Sleeping") -> "Waiting for YouTube (a few seconds)…"
                        state.message.contains("Merger") || state.message.contains("ExtractAudio") -> "Finishing the file…"
                        else -> state.message.removePrefix("[download] ").take(140)
                    }
                }
            }
            is UiState.Done -> {
                lastSaved = state.file
                b.statusText.text = getString(
                    R.string.status_done, state.file.name,
                    Formatter.formatShortFileSize(this, state.file.sizeBytes),
                )
            }
            is UiState.Failed -> b.statusText.text = "⚠️ ${state.message}"
            is UiState.Updating -> {
                b.progress.isIndeterminate = true
                b.statusText.text = state.message
            }
        }
    }

    private fun friendlyError(e: Exception): String {
        val msg = e.message.orEmpty()
        val line = msg.lines().lastOrNull { it.contains("ERROR") } ?: msg.lines().firstOrNull().orEmpty()
        val hint = if (msg.contains("403") || msg.contains("Sign in") || msg.contains("not available"))
            "\n\nYouTube may have changed something — tap “Update yt-dlp” and try again." else ""
        return line.take(300) + hint
    }
}
