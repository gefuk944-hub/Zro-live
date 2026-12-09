package com.example.studio

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.webkit.MimeTypeMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID

/**
 * Single-Copy Deduped Asset Storage for Zro live Studio media (PNG, JPG, WebP, GIF, MP4/WebM)
 * and per-screen looping audio tracks (MP3, M4A, WAV, AAC, OGG).
 *
 * - Stores every imported asset inside `filesDir/active_assets/` under a content-hash filename
 *   (`asset_<sha256_24>.<ext>`) so re-adding the same file NEVER creates duplicate copies.
 * - Automatically downscales oversized static images above `2560px` on the long edge to keep
 *   app storage small without sacrificing 2K sharpness.
 * - Immediately hard-deletes app-managed files (in both `active_assets/` and legacy `studio_media/`)
 *   when no scene references them.
 */
object StudioMediaStore {

    const val ACTIVE_ASSETS_DIR_NAME = AutoStorageCleaner.ACTIVE_ASSETS_DIR
    const val LEGACY_MEDIA_DIR_NAME = AutoStorageCleaner.LEGACY_MEDIA_DIR
    const val MAX_STATIC_IMAGE_DIM_PX = 2560
    private const val MAX_COPY_BYTES = 120L * 1024L * 1024L // 120 MB safety guard
    private const val MAX_AUDIO_COPY_BYTES = 60L * 1024L * 1024L // 60 MB audio safety guard

    data class PersistedMediaResult(
        val persistentUri: String,
        val displayName: String,
        val widthPx: Int,
        val heightPx: Int,
        val isGif: Boolean,
        val isVideo: Boolean
    )

    data class PersistedAudioResult(
        val persistentUri: String,
        val displayName: String,
        val sizeBytes: Long
    )

    suspend fun importMediaToAppStorage(
        context: Context,
        sourceUri: Uri,
        isVideoHint: Boolean
    ): Result<PersistedMediaResult> = withContext(Dispatchers.IO) {
        runCatching {
            val resolver = context.contentResolver
            val mime = resolver.getType(sourceUri).orEmpty().lowercase()
            val isVideo = isVideoHint || mime.startsWith("video/")
            val isGif = !isVideo && (mime.contains("gif") || sourceUri.toString().endsWith(".gif", ignoreCase = true))

            var ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)?.takeIf { it.isNotBlank() }
                ?: when {
                    isVideo -> "mp4"
                    isGif -> "gif"
                    mime.contains("png") -> "png"
                    mime.contains("webp") -> "webp"
                    else -> "jpg"
                }

            val dir = File(context.filesDir, ACTIVE_ASSETS_DIR_NAME).apply { if (!exists()) mkdirs() }
            val tempRaw = File(dir, "tmp_${UUID.randomUUID().toString().take(12)}.$ext")

            try {
                copyUriToFile(context, sourceUri, tempRaw, MAX_COPY_BYTES)

                // Downscale oversized static photos (> 2560px) before content-hashing to save storage
                var finalTemp = tempRaw
                if (!isVideo && !isGif) {
                    val downscaled = downscaleOversizedStaticImageIfNeeded(
                        rawFile = tempRaw,
                        dir = dir,
                        preferredExt = ext,
                        maxDimPx = MAX_STATIC_IMAGE_DIM_PX
                    )
                    if (downscaled != null) {
                        finalTemp = downscaled.first
                        ext = downscaled.second
                        if (finalTemp != tempRaw) {
                            runCatching { tempRaw.delete() }
                        }
                    }
                }

                // Content-hash deduplication: identical assets reuse ONE single file on disk
                val sha24 = computeSha256Prefix(finalTemp, 24)
                val targetFile = File(dir, "asset_${sha24}.$ext")
                val storedFile = promoteTempToDedupedTarget(finalTemp, targetFile)

                val (w, h) = if (isVideo) {
                    probeVideoDimensions(storedFile)
                } else {
                    probeImageDimensions(storedFile)
                }

                val fallbackName = when {
                    isVideo -> "Video Overlay"
                    isGif -> "Animated GIF"
                    else -> "Custom Image"
                }

                PersistedMediaResult(
                    persistentUri = Uri.fromFile(storedFile).toString(),
                    displayName = fallbackName,
                    widthPx = w,
                    heightPx = h,
                    isGif = isGif,
                    isVideo = isVideo
                )
            } catch (t: Throwable) {
                runCatching { tempRaw.delete() }
                throw t
            }
        }
    }

    /**
     * Imports a user-picked background music track into `filesDir/active_assets/` under a
     * content-hash filename (`audio_<sha256_24>.<ext>`) so identical tracks across Scenes 1–4
     * share ONE copy on disk and vanish immediately when removed from all scenes.
     */
    suspend fun importAudioToAppStorage(
        context: Context,
        sourceUri: Uri,
        preferredName: String? = null
    ): Result<PersistedAudioResult> = withContext(Dispatchers.IO) {
        runCatching {
            val resolver = context.contentResolver
            val mime = resolver.getType(sourceUri).orEmpty().lowercase()
            val rawName = preferredName?.takeIf { it.isNotBlank() } ?: sourceUri.lastPathSegment.orEmpty()
            val extFromName = rawName.substringAfterLast('.', "").lowercase()
                .takeIf { it in setOf("mp3", "m4a", "wav", "aac", "ogg", "flac", "opus") }
            val ext = extFromName
                ?: MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)?.takeIf { it.isNotBlank() }
                ?: when {
                    mime.contains("mpeg") || mime.contains("mp3") -> "mp3"
                    mime.contains("mp4") || mime.contains("m4a") -> "m4a"
                    mime.contains("wav") -> "wav"
                    mime.contains("ogg") -> "ogg"
                    mime.contains("aac") -> "aac"
                    else -> "mp3"
                }

            val dir = File(context.filesDir, ACTIVE_ASSETS_DIR_NAME).apply { if (!exists()) mkdirs() }
            val tempRaw = File(dir, "tmp_audio_${UUID.randomUUID().toString().take(12)}.$ext")
            try {
                copyUriToFile(context, sourceUri, tempRaw, MAX_AUDIO_COPY_BYTES)
                val sha24 = computeSha256Prefix(tempRaw, 24)
                val targetFile = File(dir, "audio_${sha24}.$ext")
                val storedFile = promoteTempToDedupedTarget(tempRaw, targetFile)
                val cleanDisplayName = preferredName?.takeIf { it.isNotBlank() } ?: "Audio track"
                PersistedAudioResult(
                    persistentUri = Uri.fromFile(storedFile).toString(),
                    displayName = cleanDisplayName,
                    sizeBytes = storedFile.length().coerceAtLeast(0L)
                )
            } catch (t: Throwable) {
                runCatching { tempRaw.delete() }
                throw t
            }
        }
    }

    private fun copyUriToFile(context: Context, sourceUri: Uri, outFile: File, maxBytes: Long) {
        val stream = when (sourceUri.scheme) {
            "file" -> sourceUri.path?.let { File(it) }?.takeIf { it.exists() }?.inputStream()
            else -> context.contentResolver.openInputStream(sourceUri)
        } ?: throw IllegalStateException("Unable to read selected file.")

        stream.use { input ->
            FileOutputStream(outFile).use { output ->
                val buffer = ByteArray(16 * 1024)
                var total = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    total += read
                    if (total > maxBytes) {
                        throw IllegalStateException("Selected file exceeds ${maxBytes / (1024 * 1024)} MB limit.")
                    }
                    output.write(buffer, 0, read)
                }
                output.flush()
            }
        }
    }

    /**
     * Downscales oversized static images whose long edge exceeds [maxDimPx] (`2560px`).
     * Preserves alpha transparency as PNG when present; otherwise compresses as crisp JPEG 90%.
     */
    internal fun downscaleOversizedStaticImageIfNeeded(
        rawFile: File,
        dir: File,
        preferredExt: String,
        maxDimPx: Int = MAX_STATIC_IMAGE_DIM_PX
    ): Pair<File, String>? {
        val (w, h) = probeImageDimensions(rawFile)
        val longEdge = maxOf(w, h)
        if (w <= 0 || h <= 0 || longEdge <= maxDimPx) return null

        var sample = 1
        while ((longEdge / (sample * 2)) >= maxDimPx) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeFile(rawFile.absolutePath, opts) ?: return null
        val scaled = try {
            scaleBitmapIfNeeded(decoded, maxDimPx)
        } catch (t: Throwable) {
            if (!decoded.isRecycled) decoded.recycle()
            throw t
        }
        val keepPng = preferredExt.equals("png", ignoreCase = true) || scaled.hasAlpha()
        val outExt = if (keepPng) "png" else "jpg"
        val outFormat = if (keepPng) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
        val quality = if (keepPng) 100 else 90
        val outFile = File(dir, "tmp_scaled_${UUID.randomUUID().toString().take(12)}.$outExt")
        return try {
            FileOutputStream(outFile).use { fos ->
                scaled.compress(outFormat, quality, fos)
                fos.flush()
            }
            outFile to outExt
        } finally {
            if (!scaled.isRecycled) scaled.recycle()
        }
    }

    internal fun computeSha256Prefix(file: File, hexLength: Int = 24): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { fis ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val read = fis.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        val hex = digest.digest().joinToString("") { "%02x".format(it) }
        return hex.take(hexLength.coerceIn(8, hex.length))
    }

    private fun promoteTempToDedupedTarget(tempFile: File, targetFile: File): File {
        if (targetFile.exists() && targetFile.isFile && targetFile.length() > 0L) {
            runCatching { tempFile.delete() }
            return targetFile
        }
        if (tempFile.renameTo(targetFile)) {
            return targetFile
        }
        // Fallback copy when atomic rename isn't supported across mount boundaries
        tempFile.copyTo(targetFile, overwrite = true)
        runCatching { tempFile.delete() }
        return targetFile
    }

    fun probeImageDimensions(file: File): Pair<Int, Int> {
        return runCatching {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, opts)
            opts.outWidth.coerceAtLeast(0) to opts.outHeight.coerceAtLeast(0)
        }.getOrDefault(0 to 0)
    }

    fun probeVideoDimensions(file: File): Pair<Int, Int> {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (rot == 90 || rot == 270) h to w else w to h
        } catch (_: Exception) {
            0 to 0
        } finally {
            runCatching { retriever.release() }
        }
    }

    /**
     * Computes clean aspect-matched normalized width/height for a newly added source on the canvas.
     */
    fun computeNormalizedLayerSize(
        mediaWidthPx: Int,
        mediaHeightPx: Int,
        sceneIsVertical: Boolean
    ): Pair<Float, Float> {
        if (mediaWidthPx <= 0 || mediaHeightPx <= 0) {
            return 0.44f to 0.36f
        }
        val sceneAspect = if (sceneIsVertical) 9f / 16f else 16f / 9f
        val mediaAspect = mediaWidthPx.toFloat() / mediaHeightPx.toFloat()
        val targetW = 0.48f
        val targetH = (targetW * sceneAspect / mediaAspect).coerceIn(0.14f, 0.72f)
        val adjustedW = (targetH * mediaAspect / sceneAspect).coerceIn(0.16f, 0.78f)
        return adjustedW to targetH
    }

    /**
     * Decodes a memory-safe ARGB_8888 Bitmap from a persisted file:// or content:// URI
     * for Chroma Key processing or Eyedropper color sampling.
     */
    fun decodeScaledBitmap(
        context: Context,
        uriString: String,
        isVideo: Boolean,
        maxDimensionPx: Int = 720
    ): Bitmap? {
        if (uriString.isBlank()) return null
        return runCatching {
            val uri = Uri.parse(uriString)
            if (isVideo) {
                val retriever = MediaMetadataRetriever()
                try {
                    if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
                        retriever.setDataSource(uri.path)
                    } else {
                        retriever.setDataSource(context, uri)
                    }
                    val frame = retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        ?: return@runCatching null
                    scaleBitmapIfNeeded(frame, maxDimensionPx)
                } finally {
                    runCatching { retriever.release() }
                }
            } else {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                openStream(context, uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                val rawW = bounds.outWidth
                val rawH = bounds.outHeight
                if (rawW <= 0 || rawH <= 0) return@runCatching null

                var sample = 1
                while (rawW / (sample * 2) >= maxDimensionPx && rawH / (sample * 2) >= maxDimensionPx) {
                    sample *= 2
                }
                val decodeOpts = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                val bmp = openStream(context, uri)?.use { BitmapFactory.decodeStream(it, null, decodeOpts) }
                    ?: return@runCatching null
                scaleBitmapIfNeeded(bmp, maxDimensionPx)
            }
        }.getOrNull()
    }

    private fun openStream(context: Context, uri: Uri) = when (uri.scheme) {
        "file" -> uri.path?.let { File(it) }?.takeIf { it.exists() }?.inputStream()
        else -> context.contentResolver.openInputStream(uri)
    }

    private fun scaleBitmapIfNeeded(src: Bitmap, maxDim: Int): Bitmap {
        val maxSide = maxOf(src.width, src.height)
        if (maxSide <= maxDim) {
            return if (src.config == Bitmap.Config.ARGB_8888) src else src.copy(Bitmap.Config.ARGB_8888, false)
        }
        val ratio = maxDim.toFloat() / maxSide.toFloat()
        val dstW = (src.width * ratio).toInt().coerceAtLeast(1)
        val dstH = (src.height * ratio).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(src, dstW, dstH, true)
        if (scaled != src) src.recycle()
        return scaled
    }

    /**
     * Deletes an app-private imported media/audio file immediately if it lives inside
     * `filesDir/active_assets/`, legacy `filesDir/studio_media/`, or `cacheDir/`.
     * Never deletes external gallery files.
     */
    fun deleteIfAppManaged(context: Context, uriString: String?): Boolean {
        if (uriString.isNullOrBlank()) return false
        return runCatching {
            val rawPath = AutoStorageCleaner.resolveLocalFilePath(uriString) ?: return false
            val target = File(rawPath).canonicalFile
            if (!target.exists() || !target.isFile) return false
            val activeBase = File(context.filesDir, ACTIVE_ASSETS_DIR_NAME).canonicalFile
            val legacyBase = File(context.filesDir, LEGACY_MEDIA_DIR_NAME).canonicalFile
            val cacheBase = context.cacheDir.canonicalFile
            val insideActive = target.path.startsWith(activeBase.path + File.separator)
            val insideLegacy = target.path.startsWith(legacyBase.path + File.separator)
            val insideCache = target.path.startsWith(cacheBase.path + File.separator)
            if (insideActive || insideLegacy || insideCache) {
                target.delete()
            } else {
                false
            }
        }.getOrDefault(false)
    }

    /**
     * Scans `filesDir/active_assets/` and legacy `filesDir/studio_media/` and deletes any
     * leftover media/audio files not referenced by any saved scene/layer/music/logo.
     * Returns the number of orphaned files deleted.
     */
    fun cleanupOrphanedMediaFiles(
        context: Context,
        referencedUris: Set<String>
    ): Int {
        return AutoStorageCleaner.cleanupAssetDirectories(context, referencedUris).first
    }
}
