package com.thecrudify.zdownload

import android.app.ActivityManager
import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import android.util.Log
import com.thecrudify.zdownload.data.db.AppDatabase
import com.thecrudify.zdownload.data.download.DownloadManager
import com.thecrudify.zdownload.data.download.DownloadService
import com.thecrudify.zdownload.data.prefs.AppPreferences
import com.thecrudify.zdownload.ui.AppText
import com.thecrudify.zdownload.ui.LocaleHelper
import com.thecrudify.zdownload.data.repository.LibraryRepository
import com.thecrudify.zdownload.data.repository.YoutubeDownloaderRepository
import com.thecrudify.zdownload.data.storage.MusicStorage
import com.thecrudify.zdownload.playback.PlaybackController
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async

class ZDownloadApp : Application(), ImageLoaderFactory {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    // App-wide singletons (manual dependency injection): created on first use, shared by every screen and service
    val database by lazy { AppDatabase.create(this) }
    val prefs by lazy { AppPreferences(this) }
    val storage by lazy { MusicStorage(this) }
    val engine by lazy { YoutubeDownloaderRepository(this) }
    val library by lazy { LibraryRepository(this, database.dao(), storage) }
    /** ~2 GB RAM phones: one download at a time and 16-bit images, so the app isn't killed in the background. */
    val isLowRam by lazy {
        val am = getSystemService(ActivityManager::class.java)
        am.isLowRamDevice || ActivityManager.MemoryInfo().also(am::getMemoryInfo).totalMem < LOW_RAM_BYTES
    }

    val downloads by lazy {
        DownloadManager(database.dao(), engine, library, storage, appScope, maxConcurrent = if (isLowRam) 1 else 2) {
            DownloadService.start(this)
        }
    }
    val playback by lazy { PlaybackController(this, library, prefs, mainScope) }

    /** Completes when yt-dlp & FFmpeg are ready (and yt-dlp updated, at most once a day). Await before any YoutubeDL call (share intents can arrive first). */
    lateinit var enginesReady: Deferred<Unit>
        private set

    override fun onCreate() {
        super.onCreate()
        // Keeps text built outside Compose (messages, notifications) in the chosen language.
        mainScope.launch {
            prefs.language.collect { AppText.lang = LocaleHelper.toAppLanguage(it) }
        }
        enginesReady = appScope.async {
            YoutubeDL.getInstance().init(this@ZDownloadApp)
            FFmpeg.getInstance().init(this@ZDownloadApp)
            Log.d(TAG, "YoutubeDL & FFmpeg initialized.")
            // Update before signalling ready: replacing yt-dlp while a request runs makes that request fail
            updateYtDlpIfStale()
        }
        downloads.start()
        playback.connect()
        shrinkOldArtworkOnce()
    }

    // Covers saved by older versions can be several MB each; shrink them once, in the background
    private fun shrinkOldArtworkOnce() {
        val prefs = getSharedPreferences("engine", MODE_PRIVATE)
        if (prefs.getBoolean(KEY_ARTWORK_SHRUNK, false)) return
        appScope.launch {
            runCatching { library.shrinkOldArtwork() }
                .onSuccess { prefs.edit().putBoolean(KEY_ARTWORK_SHRUNK, true).apply() }
                .onFailure { Log.w(TAG, "artwork shrink skipped: ${it.message}") }
        }
    }

    // RGB_565 halves the memory of every cover bitmap; covers have no transparency, so nothing visible is lost
    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this).allowRgb565(isLowRam).build()

    // yt-dlp must stay fresh to keep up with YouTube, but checking on every launch wastes data
    private fun updateYtDlpIfStale() {
        val prefs = getSharedPreferences("engine", MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - prefs.getLong(KEY_LAST_UPDATE, 0L) < UPDATE_INTERVAL_MS) return
        try {
            val status = YoutubeDL.getInstance().updateYoutubeDL(this)
            prefs.edit().putLong(KEY_LAST_UPDATE, now).apply()
            Log.d(TAG, "yt-dlp update: $status")
        } catch (e: Throwable) {
            Log.w(TAG, "yt-dlp update skipped: ${e.message}")
        }
    }

    private companion object {
        const val TAG = "ZDownloadApp"
        const val KEY_LAST_UPDATE = "ytdlp_last_update"
        const val KEY_ARTWORK_SHRUNK = "artwork_shrunk_v1"
        const val UPDATE_INTERVAL_MS = 24 * 60 * 60 * 1000L
        const val LOW_RAM_BYTES = 2560L * 1024 * 1024 // a "2 GB" phone reports ~1.8 GB, a "3 GB" one ~2.8 GB
    }
}
