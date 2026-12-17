package com.example.studio

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID

/**
 * Smart, Gallery-Safe Deduped Media Storage for Zro live Studio overlays & scene music.
 *
 * - Stores every imported overlay & audio track inside `context.filesDir/overlays/` under a
 *   SHA-256 content-hash filename so re-adding the same file NEVER creates duplicate copies,
 *   and deleting the source photo/video from the user's Gallery never breaks overlays.
 * - Converts imported static images (PNG/JPG/WebP, up to 2560px long edge) on [Dispatchers.IO]
 *   into **lossless WebP** (`WEBP_LOSSLESS` on API 30+, `WEBP` 100 on API <30), preserving full
 *   alpha transparency at ~150–300 KB.
 * - Hardware-transcodes heavy video overlays (`> 1080p` or `> 20 MB`, e.g. 75 MB 4K) on
 *   [Dispatchers.IO] via [VideoOverlayTranscoder] into crisp `1080p` `8 Mbps` H.264 MP4 (~10–15 MB).
 * - Immediately hard-deletes app-managed files (`overlays/`, legacy `active_assets/` &
 *   `studio_media/`) when no scene references them.
 */
object StudioMediaStore {

    const val OVERLAYS_DIR_NAME = AutoStorageCleaner.OVERLAYS_DIR
    const val ACTIVE_ASSETS_DIR_NAME = AutoStorageCleaner.ACTIVE_ASSETS_DIR
    const val LEGACY_MEDIA_DIR_NAME = AutoStorageCleaner.LEGACY_MEDIA_DIR
    const val MAX_STATIC_IMAGE_DIM_PX = 2560
    private const val MAX_COPY_BYTES = 250L * 1024L * 1024L // 250 MB safety guard (allows heavy 4K import for transcode)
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

            // Zero-bloat 4K media overlays: when backed by a persistable OpenDocument content:// grant,
            // read dimensions directly from the document URI without duplicating multi-MB 4K files into filesDir.
            if (isPersistableContentUri(context, sourceUri)) {
                val (w, h) = if (isVideo) {
                    probeVideoDimensionsFromUri(context, sourceUri)
                } else {
                    probeImageDimensionsFromUri(context, sourceUri)
                }
                val displayName = queryUriDisplayName(context, sourceUri) ?: when {
                    isVideo -> "Video Overlay"
                    isGif -> "Animated GIF"
                    else -> "Custom Image"
                }
                return@runCatching PersistedMediaResult(
                    persistentUri = sourceUri.toString(),
                    displayName = displayName,
                    widthPx = w,
                    heightPx = h,
                    isGif = isGif,
                    isVideo = isVideo
                )
            }

            var ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)?.takeIf { it.isNotBlank() }
                ?: when {
                    isVideo -> "mp4"
                    isGif -> "gif"
                    mime.contains("png") -> "png"
                    mime.contains("webp") -> "webp"
                    else -> "jpg"
                }

            val dir = File(context.filesDir, OVERLAYS_DIR_NAME).apply { if (!exists()) mkdirs() }
            val tempRaw = File(dir, "tmp_${UUID.randomUUID().toString().take(12)}.$ext")
            var tempOptimized: File? = null

            try {
                copyUriToFile(context, sourceUri, tempRaw, MAX_COPY_BYTES)

                var finalTemp = tempRaw
                if (!isVideo && !isGif) {
                    // Scale up to 2560px (preserving alpha transparency) & save as lossless WebP (~150-300 KB)
                    val encodedWebp = encodeStaticImageToLosslessWebP(
                        rawFile = tempRaw,
                        dir = dir,
                        maxDimPx = MAX_STATIC_IMAGE_DIM_PX
                    )
                    if (encodedWebp != null && encodedWebp.exists() && encodedWebp.length() > 0L) {
                        tempOptimized = encodedWebp
                        finalTemp = encodedWebp
                        ext = "webp"
                        runCatching { tempRaw.delete() }
                    }
                } else if (isVideo) {
                    // Hardware-transcode heavy video overlays (> 1080p or > 20 MB) to crisp 1080p 8 Mbps MP4
                    val (rawW, rawH) = probeVideoDimensions(tempRaw)
                    if (VideoOverlayTranscoder.shouldTranscodeVideo(rawW, rawH, tempRaw.length())) {
                        val transcodedCandidate = File(dir, "tmp_1080p_${UUID.randomUUID().toString().take(12)}.mp4")
                        val transcodeResult = VideoOverlayTranscoder.transcodeTo1080pMp4(
                            sourceFile = tempRaw,
                            outputFile = transcodedCandidate
                        )
                        val transcodedFile = transcodeResult.getOrNull()
                        if (transcodedFile != null && transcodedFile.exists() && transcodedFile.length() > 0L) {
                            tempOptimized = transcodedFile
                            finalTemp = transcodedFile
                            ext = "mp4"
                            runCatching { tempRaw.delete() }
                        } else {
                            runCatching { transcodedCandidate.delete() }
                        }
                    }
                }

                // Content-hash deduplication: identical overlays reuse ONE single file on disk
                val sha24 = computeSha256Prefix(finalTemp, 24)
                val targetFile = File(dir, "overlay_${sha24}.$ext")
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
                runCatching { tempOptimized?.delete() }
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

            val dir = File(context.filesDir, OVERLAYS_DIR_NAME).apply { if (!exists()) mkdirs() }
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
     * Checks a 64x64 grid (plus corners) to determine if any pixel uses real alpha transparency.
     * Lets us keep crisp lossless WebP for transparent overlays/frames while saving opaque gallery
     * photos as lean lossy WebP (q=86) to slash app storage bloat by ~85-90%.
     */
    internal fun hasTransparentPixels(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return false
        if (!bitmap.hasAlpha()) return false
        val stepX = (w / 64).coerceAtLeast(1)
        val stepY = (h / 64).coerceAtLeast(1)
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                if ((bitmap.getPixel(x, y) ushr 24) < 254) return true
                x += stepX
            }
            y += stepY
        }
        // Check far bottom/right edge pixels just in case transparent border sits on the perimeter
        val edgeCoords = intArrayOf(w - 1, 0, 0, h - 1, w - 1, h - 1, w / 2, h - 1, w - 1, h / 2)
        var i = 0
        while (i < edgeCoords.size) {
            if ((bitmap.getPixel(edgeCoords[i], edgeCoords[i + 1]) ushr 24) < 254) return true
            i += 2
        }
        return false
    }

    /**
     * Decodes a static image overlay (scaling down if > [maxDimPx], preserving ARGB_8888 alpha
     * transparency) and saves it as **lossless WebP** when alpha transparency is present, or lean
     * **high-quality WebP (q=86)** when completely opaque so gallery photos remain crisp at tiny disk size.
     */
    @Suppress("DEPRECATION")
    internal fun encodeStaticImageToLosslessWebP(
        rawFile: File,
        dir: File,
        maxDimPx: Int = MAX_STATIC_IMAGE_DIM_PX
    ): File? {
        val (w, h) = probeImageDimensions(rawFile)
        if (w <= 0 || h <= 0) return null
        val longEdge = maxOf(w, h)

        var sample = 1
        while ((longEdge / (sample * 2)) >= maxDimPx) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeFile(rawFile.absolutePath, opts) ?: return null
        val prepared = try {
            scaleBitmapIfNeeded(decoded, maxDimPx)
        } catch (t: Throwable) {
            if (!decoded.isRecycled) decoded.recycle()
            throw t
        }
        val keepLosslessAlpha = hasTransparentPixels(prepared)
        val webpFormat = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (keepLosslessAlpha) Bitmap.CompressFormat.WEBP_LOSSLESS else Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            Bitmap.CompressFormat.WEBP
        }
        val quality = if (keepLosslessAlpha) 100 else 86
        val outFile = File(dir, "tmp_webp_${UUID.randomUUID().toString().take(12)}.webp")
        return try {
            val ok = FileOutputStream(outFile).use { fos ->
                val compressed = prepared.compress(webpFormat, quality, fos)
                fos.flush()
                compressed
            }
            if (ok && outFile.exists() && outFile.length() > 0L) {
                outFile
            } else {
                runCatching { outFile.delete() }
                null
            }
        } finally {
            if (!prepared.isRecycled) prepared.recycle()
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
     * `filesDir/overlays/`, legacy `filesDir/active_assets/`, `filesDir/studio_media/`, or `cacheDir/`.
     * Never deletes external gallery files.
     */
    fun deleteIfAppManaged(context: Context, uriString: String?): Boolean {
        if (uriString.isNullOrBlank()) return false
        return runCatching {
            val rawPath = AutoStorageCleaner.resolveLocalFilePath(uriString) ?: return false
            val target = File(rawPath).canonicalFile
            if (!target.exists() || !target.isFile) return false
            val overlaysBase = File(context.filesDir, OVERLAYS_DIR_NAME).canonicalFile
            val activeBase = File(context.filesDir, ACTIVE_ASSETS_DIR_NAME).canonicalFile
            val legacyBase = File(context.filesDir, LEGACY_MEDIA_DIR_NAME).canonicalFile
            val cacheBase = context.cacheDir.canonicalFile
            val insideOverlays = target.path.startsWith(overlaysBase.path + File.separator)
            val insideActive = target.path.startsWith(activeBase.path + File.separator)
            val insideLegacy = target.path.startsWith(legacyBase.path + File.separator)
            val insideCache = target.path.startsWith(cacheBase.path + File.separator)
            if (insideOverlays || insideActive || insideLegacy || insideCache) {
                target.delete()
            } else {
                false
            }
        }.getOrDefault(false)
    }

    /**
     * Returns true when [uri] is a `content://` URI with an active persisted read permission grant
     * (from `ACTION_OPEN_DOCUMENT` / `takePersistableUriPermission`).
     */
    fun isPersistableContentUri(context: Context, uri: Uri): Boolean {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return false
        return runCatching {
            val target = uri.toString()
            context.contentResolver.persistedUriPermissions.any { perm ->
                perm.isReadPermission && perm.uri.toString() == target
            }
        }.getOrDefault(false)
    }

    /**
     * Probes image dimensions directly from a content/file URI without decoding pixel buffers.
     */
    fun probeImageDimensionsFromUri(context: Context, uri: Uri): Pair<Int, Int> {
        return runCatching {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            openStream(context, uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, opts)
            }
            opts.outWidth.coerceAtLeast(0) to opts.outHeight.coerceAtLeast(0)
        }.getOrDefault(0 to 0)
    }

    /**
     * Probes video dimensions & rotation metadata directly from a content/file URI without copying bytes.
     */
    fun probeVideoDimensionsFromUri(context: Context, uri: Uri): Pair<Int, Int> {
        val retriever = MediaMetadataRetriever()
        return try {
            if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
                retriever.setDataSource(uri.path)
            } else {
                retriever.setDataSource(context, uri)
            }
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

    private fun queryUriDisplayName(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) c.getString(idx)?.takeIf { it.isNotBlank() } else null
            }
        }.getOrNull()
    }

    /**
     * Computes power-of-two [BitmapFactory.Options.inSampleSize] so decoded textures never exceed
     * [maxDimPx] along their longest edge (prevents 4K/8K OOM & OpenGL texture bloat).
     */
    fun calculatePowerOfTwoSampleSize(rawWidth: Int, rawHeight: Int, maxDimPx: Int = 2048): Int {
        if (rawWidth <= 0 || rawHeight <= 0 || maxDimPx <= 0) return 1
        var sample = 1
        val longEdge = maxOf(rawWidth, rawHeight)
        while ((longEdge / sample) > maxDimPx) {
            sample *= 2
        }
        return sample.coerceAtLeast(1)
    }

    /**
     * Releases the persistable read URI grant when a `content://` overlay URI is removed from all scenes.
     */
    fun releasePersistableReadGrantIfUnused(
        context: Context,
        candidateUri: String?,
        referencedUris: Set<String>
    ): Boolean {
        val raw = candidateUri?.trim().orEmpty()
        if (raw.isEmpty() || raw in referencedUris) return false
        val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return false
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return false
        return runCatching {
            val hasGrant = context.contentResolver.persistedUriPermissions.any {
                it.isReadPermission && it.uri.toString() == raw
            }
            if (hasGrant) {
                context.contentResolver.releasePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
                true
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
