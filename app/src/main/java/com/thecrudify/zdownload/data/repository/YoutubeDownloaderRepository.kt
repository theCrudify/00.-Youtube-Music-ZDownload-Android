package com.thecrudify.zdownload.data.repository

import com.thecrudify.zdownload.ui.t
import android.content.Context
import android.util.Log
import com.thecrudify.zdownload.ZDownloadApp
import com.thecrudify.zdownload.data.download.YtDlp
import com.thecrudify.zdownload.data.model.AudioFormat
import com.thecrudify.zdownload.data.model.TrackInfo
import com.thecrudify.zdownload.data.storage.safeFileName
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class DownloadedFiles(val audio: File, val artwork: File?)

/**
 * The yt-dlp engine: resolves a link and produces an audio file in a private work folder.
 * Queueing, states and the library are handled by DownloadManager / LibraryRepository.
 *
 * Note: do NOT force `--extractor-args youtube:player_client=…`. With `android` YouTube only
 * offers format 18 (360p video, ~96kbps audio): 3x the data and lower quality than the
 * audio-only Opus/M4A streams yt-dlp's default client selection gets.
 */
class YoutubeDownloaderRepository(private val context: Context) {

    // yt-dlp's metadata from analysis, reused by the download so it doesn't extract twice
    private fun infoFile(sourceId: String) =
        File(File(context.cacheDir, "info").apply { mkdirs() }, safeFileName(sourceId) + ".json")

    /** Per download, so a paused/failed one keeps its `.part` file and resumes instead of restarting. */
    fun workDir(sourceId: String, format: AudioFormat) =
        File(File(context.cacheDir, "download"), workDirName(sourceId, format))

    fun workDirName(sourceId: String, format: AudioFormat) = safeFileName(sourceId) + "-" + format.name

    // Engine init failures can be Errors (e.g. ExceptionInInitializerError); turn them into a shown message, not a crash
    private suspend fun awaitEngines() = try {
        (context.applicationContext as ZDownloadApp).enginesReady.await()
    } catch (e: Error) {
        throw IllegalStateException(t("Engine gagal dimuat: ", "Engine failed to load: ") + e.message, e)
    }

    suspend fun fetchTrackInfo(url: String): Result<TrackInfo> = withContext(Dispatchers.IO) {
        try {
            require(YtDlp.isSupportedUrl(url)) { t("Link harus dari YouTube atau YouTube Music.", "The link must be from YouTube or YouTube Music.") }
            awaitEngines()
            val request = YoutubeDLRequest(url)
            request.addOption("--dump-json")
            // Share links often carry &list=…; without this yt-dlp resolves the whole playlist
            request.addOption("--no-playlist")
            val json = YoutubeDL.getInstance().execute(request).out
            val info = JSONObject(json)
            val track = TrackInfo(
                id = info.optString("id"),
                title = info.optString("title", "Unknown Track"),
                uploader = info.optString("uploader", "Unknown Artist"),
                durationSeconds = info.optDouble("duration", 0.0).toLong(),
                thumbnailUrl = info.optString("thumbnail"),
                originalUrl = url
            )
            require(track.id.isNotBlank()) { t("yt-dlp tidak mengembalikan ID video.", "yt-dlp returned no video ID.") }
            infoFile(track.id).writeText(json)
            Result.success(track)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Finds songs on YouTube Music by name; the picked result then goes through [fetchTrackInfo] like a pasted link.
     * Asks YouTube Music directly first: one small request, with artist and duration. That endpoint is
     * unofficial, so when it fails or changes shape, yt-dlp's slower title-only search takes over.
     */
    suspend fun search(query: String): Result<List<TrackInfo>> = withContext(Dispatchers.IO) {
        try {
            runCatching { searchMusicApi(query) }
                .onFailure { Log.w("Search", "YouTube Music API search failed, using yt-dlp: ${it.message}") }
                .getOrNull()?.takeIf { it.isNotEmpty() }?.let { return@withContext Result.success(it) }
            awaitEngines()
            // "#songs" = YouTube Music's Songs tab: audio tracks, not music videos or podcasts
            val request = YoutubeDLRequest("https://music.youtube.com/search?q=${URLEncoder.encode(query, "UTF-8")}#songs")
            request.addOption("--flat-playlist")
            request.addOption("--dump-single-json")
            request.addOption("--playlist-end", SEARCH_LIMIT.toString())
            val entries = JSONObject(YoutubeDL.getInstance().execute(request).out).optJSONArray("entries")
            Result.success(List(entries?.length() ?: 0) { entries!!.getJSONObject(it) }.mapNotNull { e ->
                val id = e.optString("id").ifBlank { return@mapNotNull null }
                TrackInfo(
                    id = id,
                    title = e.optString("title").ifBlank { return@mapNotNull null },
                    uploader = sequenceOf("uploader", "channel").map { e.optString(it) }.firstOrNull { it.isNotBlank() && it != "null" }.orEmpty(),
                    durationSeconds = e.optDouble("duration", 0.0).let { if (it.isNaN()) 0L else it.toLong() },
                    thumbnailUrl = "https://i.ytimg.com/vi/$id/mqdefault.jpg",
                    originalUrl = "https://music.youtube.com/watch?v=$id"
                )
            })
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun searchMusicApi(query: String): List<TrackInfo> {
        val body = JSONObject()
            .put("query", query)
            .put("params", SONGS_FILTER)
            .put("context", JSONObject().put("client", JSONObject()
                .put("clientName", "WEB_REMIX")
                // The web player's version is "1.<date>.01.00"; a stale date gets an old page layout
                .put("clientVersion", "1.${SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())}.01.00")))
        val connection = (URL("https://music.youtube.com/youtubei/v1/search?prettyPrint=false").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 10_000
            readTimeout = 10_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Origin", "https://music.youtube.com")
            setRequestProperty("User-Agent", "Mozilla/5.0")
        }
        try {
            connection.outputStream.use { it.write(body.toString().toByteArray()) }
            val rows = ArrayList<JSONObject>()
            collectSongRows(JSONObject(connection.inputStream.bufferedReader().use { it.readText() }), rows)
            return rows.mapNotNull { row ->
                val id = row.optJSONObject("playlistItemData")?.optString("videoId").orEmpty().ifBlank { return@mapNotNull null }
                val (artist, seconds) = YtDlp.parseSongLine(columnText(row, 1))
                TrackInfo(
                    id = id,
                    title = columnText(row, 0).ifBlank { return@mapNotNull null },
                    uploader = artist,
                    durationSeconds = seconds,
                    thumbnailUrl = "https://i.ytimg.com/vi/$id/mqdefault.jpg",
                    originalUrl = "https://music.youtube.com/watch?v=$id"
                )
            }.take(SEARCH_LIMIT)
        } finally {
            connection.disconnect()
        }
    }

    // Song rows sit several levels deep and the nesting changes between page layouts, so walk the whole reply
    private fun collectSongRows(node: Any?, into: MutableList<JSONObject>) {
        when (node) {
            is JSONObject -> node.keys().forEach { key ->
                val child = node.opt(key)
                if (key == "musicResponsiveListItemRenderer" && child is JSONObject) into += child else collectSongRows(child, into)
            }
            is JSONArray -> for (i in 0 until node.length()) collectSongRows(node.opt(i), into)
        }
    }

    private fun columnText(row: JSONObject, column: Int): String {
        val runs = row.optJSONArray("flexColumns")?.optJSONObject(column)
            ?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")?.optJSONObject("text")?.optJSONArray("runs")
        return List(runs?.length() ?: 0) { runs!!.optJSONObject(it)?.optString("text").orEmpty() }.joinToString("")
    }

    /**
     * Runs yt-dlp to completion and returns the files it left in the work folder.
     * Throws when yt-dlp fails or the process is destroyed via [stop].
     *
     * @param isStopped true once the caller asked to pause/cancel, so a kill isn't retried as a failure
     */
    suspend fun download(
        sourceId: String,
        sourceUrl: String,
        format: AudioFormat,
        processId: String,
        isStopped: () -> Boolean,
        onProgress: (fraction: Float, etaSeconds: Long, line: String) -> Unit
    ): DownloadedFiles = withContext(Dispatchers.IO) {
        awaitEngines()
        // Private cache, not the music folder: yt-dlp drops .part/.webp/.json helpers next to the output
        val workDir = workDir(sourceId, format).apply { mkdirs() }
        val info = infoFile(sourceId)

        fun run(reuseInfo: Boolean) {
            val request = if (reuseInfo) {
                YoutubeDLRequest(emptyList()).apply { addOption("--load-info-json", info.absolutePath) }
            } else {
                YoutubeDLRequest(sourceUrl)
            }
            request.addOption("-x")
            request.addOption("--audio-format", format.formatKey)
            request.addOption("--audio-quality", "0")
            // Keep the cover file as well as embedding it: the library shows it without re-reading the audio
            request.addOption("--write-thumbnail")
            request.addOption("--embed-thumbnail")
            request.addOption("--add-metadata")
            request.addOption("--parse-metadata", "uploader:%(artist)s")
            request.addOption("--parse-metadata", "title:%(title)s")
            request.addOption("--trim-filenames", "100")
            request.addOption("-o", "${workDir.absolutePath}/%(title)s.%(ext)s")
            request.addOption("--no-playlist")

            YoutubeDL.getInstance().execute(request, processId) { progress, eta, line ->
                onProgress((progress / 100f).coerceIn(0f, 1f), eta, line)
            }
        }

        val canReuseInfo = info.exists()
        try {
            run(reuseInfo = canReuseInfo)
        } catch (e: YoutubeDLException) {
            // Saved stream URLs expire after a few hours; extract again from the link
            if (!canReuseInfo || isStopped()) throw e
            run(reuseInfo = false)
        }

        val files = workDir.listFiles()?.filter { it.isFile }.orEmpty()
        val audio = files.filter { it.extension.lowercase() !in HELPER_EXTENSIONS }.maxByOrNull { it.length() }
            ?: error(t("yt-dlp selesai tanpa menghasilkan file audio", "yt-dlp finished without producing an audio file"))
        DownloadedFiles(audio, files.firstOrNull { it.extension.lowercase() in IMAGE_EXTENSIONS })
    }

    /** Kills the running yt-dlp process for [processId]; its `.part` file stays for a later resume. */
    fun stop(processId: String) {
        runCatching { YoutubeDL.getInstance().destroyProcessById(processId) }
    }

    fun clearWork(sourceId: String, format: AudioFormat) {
        workDir(sourceId, format).deleteRecursively()
    }

    private companion object {
        const val SEARCH_LIMIT = 15
        // YouTube Music's own code for the "Songs" tab of a search
        const val SONGS_FILTER = "EgWKAQIIAWoMEA4QChADEAQQCRAF"
        val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp")
        val HELPER_EXTENSIONS = IMAGE_EXTENSIONS + setOf("part", "ytdl", "json", "tmp")
    }
}
