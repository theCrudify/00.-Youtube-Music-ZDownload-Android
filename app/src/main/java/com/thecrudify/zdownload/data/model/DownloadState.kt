package com.thecrudify.zdownload.data.model

import com.thecrudify.zdownload.ui.t
import java.io.File

sealed interface DownloadState {
    object Idle : DownloadState
    data class FetchingInfo(val message: String = t("Mengambil informasi lagu...", "Fetching track info...")) : DownloadState
    /** Songs found for a typed [query]; picking one continues as if its link had been pasted. */
    data class SearchResults(val query: String, val results: List<TrackInfo>) : DownloadState
    data class TrackLoaded(val trackInfo: TrackInfo) : DownloadState
    data class Downloading(
        val trackInfo: TrackInfo,
        val progress: Float,
        val statusMessage: String
    ) : DownloadState
    data class Success(
        val trackInfo: TrackInfo,
        val file: File,
        val fileName: String,
        val trackId: String? = null
    ) : DownloadState
    data class Error(val message: String) : DownloadState
}
