package com.alabban.ytgrab

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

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

    /** Set by the screen right before it starts [DownloadService]. */
    @Volatile var pendingJob: DownloadJob? = null
}

/** Everything the download service needs; handed over in memory (same process). */
data class DownloadJob(
    val url: String,
    val format: Format,
    val details: VideoDetails?,
    val quality: Quality?,
    val what: String,
)
