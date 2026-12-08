package com.thecrudify.zdownload.data.storage

import com.thecrudify.zdownload.ui.t
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.StatFs
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

/** Characters Android/FAT filesystems reject, plus control characters. Titles come from the internet: never trust them. */
private val ILLEGAL = Regex("""[\\/:*?"<>|\u0000-\u001F]""")

/** A filesystem-safe name for one path segment. */
fun safeFileName(raw: String, fallback: String = "Unknown"): String {
    val cleaned = raw.replace(ILLEGAL, " ").replace(Regex("\\s+"), " ").trim().trim('.')
    return cleaned.take(80).trim().ifEmpty { fallback }
}

/**
 * Owns every file the app writes:
 *  - audio:   Android/media/<package>/Music/<Artist>/<Title>.<ext>  (visible to other players, no permission needed)
 *  - artwork: <internal files>/artwork/<trackId>.<ext>
 *  - temp:    <cache>/download/…  (partial downloads; safe to clear when nothing is downloading)
 */
class MusicStorage(private val context: Context) {

    val musicDir: File
        get() {
            val base = context.externalMediaDirs.firstOrNull { it != null }
                ?: context.getExternalFilesDir(null)
                ?: context.filesDir
            return File(base, "Music").apply { mkdirs() }
        }

    val artworkDir: File get() = File(context.filesDir, "artwork").apply { mkdirs() }
    val tempDir: File get() = File(context.cacheDir, "download").apply { mkdirs() }

    fun freeBytes(): Long = runCatching { StatFs(musicDir.path).availableBytes }.getOrDefault(0L)
    fun totalBytes(): Long = runCatching { StatFs(musicDir.path).totalBytes }.getOrDefault(0L)

    /** A free path for a new track; appends " (2)", " (3)"… instead of overwriting a different song. */
    fun newTrackFile(artist: String, title: String, extension: String): File {
        val dir = File(musicDir, safeFileName(artist, "Unknown Artist")).apply { mkdirs() }
        val name = safeFileName(title, "Unknown Track")
        var candidate = File(dir, "$name.$extension")
        var n = 2
        while (candidate.exists()) candidate = File(dir, "$name ($n).$extension").also { n++ }
        return candidate
    }

    /**
     * Moves a finished temp file into place atomically: the copy lands next to the target as `.part`
     * and is renamed only once complete, so a crash never leaves a half-written song in the library.
     */
    fun commit(source: File, target: File) {
        target.parentFile?.mkdirs()
        val part = File(target.parentFile, target.name + ".part")
        try {
            source.copyTo(part, overwrite = true)
            if (part.length() != source.length()) throw IOException(t("Salinan file tidak lengkap", "File copy is incomplete"))
            if (!part.renameTo(target)) throw IOException(t("Gagal menyimpan ${target.name}", "Couldn't save ${target.name}"))
        } finally {
            part.delete()
        }
        source.delete()
    }

    fun saveArtwork(trackId: String, bytes: ByteArray, extension: String = "jpg"): String {
        deleteArtwork(trackId)
        return writeArtwork(trackId, bytes, extension)
    }

    /** Writes a cover file (shrunk when oversized) and leaves the track's other cover files alone. */
    fun writeArtwork(trackId: String, bytes: ByteArray, extension: String = "jpg"): String {
        val small = shrinkArtwork(bytes)
        val data = small ?: bytes
        val ext = if (small != null) "jpg" else extension
        // Timestamp in the name: a replaced cover gets a new path, so image caches cannot show the old one
        return File(artworkDir, "$trackId-${System.currentTimeMillis()}.$ext").apply { writeBytes(data) }.absolutePath
    }

    /**
     * Re-encodes covers larger than [MAX_ARTWORK_PX] as a smaller JPEG; null when already small or not decodable.
     * A 3000px cover is several MB on disk and ~36 MB of RAM to decode, for no visible gain on a phone.
     */
    fun shrinkArtwork(bytes: ByteArray): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        if (longest <= MAX_ARTWORK_PX) return null
        var sample = 1
        while (longest / (sample * 2) >= MAX_ARTWORK_PX) sample *= 2
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: return null
        val scale = MAX_ARTWORK_PX.toFloat() / maxOf(decoded.width, decoded.height)
        val bitmap = if (scale < 1f) {
            Bitmap.createScaledBitmap(decoded, (decoded.width * scale).toInt(), (decoded.height * scale).toInt(), true)
        } else decoded
        if (bitmap !== decoded) decoded.recycle()
        return ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
            bitmap.recycle()
            out.toByteArray()
        }
    }

    fun deleteArtwork(trackId: String) {
        artworkDir.listFiles { f -> f.name.startsWith(trackId) }?.forEach { it.delete() }
    }

    fun sizeOf(dir: File): Long = dir.walkBottomUp().filter { it.isFile }.sumOf { it.length() }

    /** Removes partial downloads except the work folders still in use. Returns bytes freed. */
    fun clearTemp(keep: Set<String> = emptySet()): Long {
        var freed = 0L
        tempDir.listFiles()?.filter { it.name !in keep }?.forEach {
            freed += sizeOf(it)
            it.deleteRecursively()
        }
        return freed
    }

    private companion object {
        const val MAX_ARTWORK_PX = 1000
    }
}
