package com.thecrudify.zdownload.data.model

import com.thecrudify.zdownload.ui.components.formatDuration

data class TrackInfo(
    val id: String,
    val title: String,
    val uploader: String,
    val durationSeconds: Long,
    val thumbnailUrl: String,
    val originalUrl: String
) {
    val formattedDuration: String get() = formatDuration(durationSeconds * 1000)
}
