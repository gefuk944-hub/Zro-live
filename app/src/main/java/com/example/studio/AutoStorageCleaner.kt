package com.example.studio

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Automatic Orphaned-File & Cache Reaper for Zro live.
 *
 * Keeps app storage lean (shrinking back immediately after deleting layers, music tracks,
 * logos, or resetting scenes) by:
 * 1. Building a canonical whitelist of all files currently referenced by active/saved layers
 *    (including merged children) and background music tracks across Scenes 1–4, plus custom
 *    logo and stream thumbnail URIs.
 * 2. Immediately deleting every unreferenced file inside `filesDir/active_assets/`, legacy
 *    `filesDir/studio_media/`, and temporary media folders.
 * 3. Sweeping stale temp files inside `cacheDir` and `codeCacheDir`.
 * 4. Capping WebView HTTP/GPU/Code disk caches while STRICTLY preserving login cookies,
 *    `Cookies`, `Local Storage`, `Session Storage`, `IndexedDB`, and `Preferences`.
 */
object AutoStorageCleaner {

    const val OVERLAYS_DIR = "overlays"
    const val ACTIVE_ASSETS_DIR = "active_assets"
    const val LEGACY_MEDIA_DIR = "studio_media"
    const val COIL_CACHE_DIR = "coil_image_cache"
    const val MAX_COIL_DISK_CACHE_BYTES = 15L * 1024L * 1024L
    const val MAX_WEBVIEW_CACHE_BYTES = 12L * 1024L * 1024L

    private val protectedWebViewNames = setOf(
        "cookies",
        "cookies-journal",
        "local storage",
        "session storage",
        "indexeddb",
        "preferences",
        "web data",
        "web data-journal",
        "login data",
        "login data-journal",
        "shared_proto_db",
        "network persistent state"
    )

    private val leftoverVideoExtensions = setOf("mp4", "mkv", "webm", "mov", "3gp", "avi", "m4v")

    private val cleanupRunning = AtomicBoolean(false)

    data class CleanupReport(
        val deletedAssetFiles: Int = 0,
        val deletedCacheFiles: Int = 0,
        val reclaimedBytes: Long = 0L
    )

    /**
     * Collects every active/saved media & audio URI across all workspaces (Scenes 1–4,
     * nested merged layers, scene background music) plus extra URIs (custom logo, thumbnail).
     */
    fun collectReferencedUris(
        workspaces: Collection<StudioWorkspaceState>,
        extraUris: Collection<String?> = emptyList()
    ): Set<String> {
        val result = HashSet<String>()
        fun collectLayerUris(layer: SceneLayer) {
            layer.mediaUri?.trim()?.takeIf { it.isNotEmpty() }?.let { result.add(it) }
            if (layer.mergedChildren.isNotEmpty()) {
                layer.mergedChildren.forEach { child -> collectLayerUris(child) }
            }
        }
        workspaces.forEach { ws ->
            ws.scenes.values.forEach { scene ->
                scene.backgroundMusicUri?.trim()?.takeIf { it.isNotEmpty() }?.let { result.add(it) }
                scene.layers.forEach { layer -> collectLayerUris(layer) }
            }
        }
        extraUris.forEach { raw ->
            raw?.trim()?.takeIf { it.isNotEmpty() }?.let { result.add(it) }
        }
        return result
    }

    /**
     * Resolves a `file://` URI or absolute path into a local file path, or null for content/http URIs.
     */
    fun resolveLocalFilePath(uriString: String?): String? {
        val trimmed = uriString?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val uri = Uri.parse(trimmed)
        return when {
            uri.scheme == "file" -> uri.path
            uri.scheme.isNullOrBlank() && trimmed.startsWith("/") -> trimmed
            else -> null
        }
    }

    /**
     * Converts a set of raw URI strings into canonical file paths for safe deduplicated comparison.
     */
    fun canonicalizeReferencedPaths(referencedUris: Set<String>): Set<String> {
        val canonical = HashSet<String>(referencedUris.size)
        referencedUris.forEach { uriStr ->
            val path = resolveLocalFilePath(uriStr)
            if (!path.isNullOrBlank()) {
                runCatching { File(path).canonicalPath }.getOrNull()?.let { canonical.add(it) }
            }
        }
        return canonical
    }

    /**
     * Sweeps ONLY the managed asset directories (`filesDir/active_assets/` and legacy
     * `filesDir/studio_media/`) plus temporary `tmp_*` folders in `filesDir`, deleting every
     * file not present in [referencedUris].
     */
    fun cleanupAssetDirectories(
        context: Context,
        referencedUris: Set<String>
    ): Pair<Int, Long> {
        val canonicalReferenced = canonicalizeReferencedPaths(referencedUris)
        var deletedCount = 0
        var reclaimedBytes = 0L

        val assetDirs = listOf(
            File(context.filesDir, OVERLAYS_DIR),
            File(context.filesDir, ACTIVE_ASSETS_DIR),
            File(context.filesDir, LEGACY_MEDIA_DIR)
        )

        assetDirs.forEach { dir ->
            if (dir.exists() && dir.isDirectory) {
                val (count, bytes) = sweepDirectoryForOrphans(dir, canonicalReferenced)
                deletedCount += count
                reclaimedBytes += bytes
            }
        }

        // Remove any leftover temporary import directories/files or copied video blobs under filesDir
        context.filesDir.listFiles()?.forEach { entry ->
            val lower = entry.name.lowercase()
            if (lower.startsWith("tmp_") || lower.startsWith("temp_media") || isOrphanedVideoFile(entry, canonicalReferenced)) {
                val (count, bytes) = deleteRecursivelySafe(entry, canonicalReferenced)
                deletedCount += count
                reclaimedBytes += bytes
            }
        }

        // Sweep any leftover copied/transcoded videos inside getExternalFilesDir(null)
        runCatching {
            context.getExternalFilesDir(null)?.let { extFiles ->
                val (extCount, extBytes) = sweepLeftoverVideoBlobs(extFiles, canonicalReferenced)
                deletedCount += extCount
                reclaimedBytes += extBytes
            }
        }

        return deletedCount to reclaimedBytes
    }

    /**
     * Runs the full background cleanup pass on [Dispatchers.IO]:
     * - Sweeps orphaned assets in `filesDir/active_assets/` and `filesDir/studio_media/`
     * - Sweeps stale temp media / cache files in `cacheDir` and `codeCacheDir`
     * - Caps WebView disk caches while preserving all login cookies and web storage
     */
    suspend fun runCleanup(
        context: Context,
        referencedUris: Set<String>,
        pruneWebViewCache: Boolean = true,
        maxWebViewCacheBytes: Long = MAX_WEBVIEW_CACHE_BYTES
    ): CleanupReport = withContext(Dispatchers.IO) {
        if (!cleanupRunning.compareAndSet(false, true)) {
            return@withContext CleanupReport()
        }
        try {
            val appCtx = context.applicationContext ?: context
            val canonicalReferenced = canonicalizeReferencedPaths(referencedUris)

            // 1. Delete unreferenced asset files immediately
            val (deletedAssets, assetBytes) = cleanupAssetDirectories(appCtx, referencedUris)

            var deletedCache = 0
            var cacheBytes = 0L

            // 2. Sweep temporary cache files in cacheDir (preserving Coil & WebView dirs for bounded pruning)
            appCtx.cacheDir?.let { cacheRoot ->
                cacheRoot.listFiles()?.forEach { entry ->
                    val nameLower = entry.name.lowercase()
                    when {
                        nameLower == COIL_CACHE_DIR -> {
                            val (c, b) = pruneDirectoryToBudget(entry, MAX_COIL_DISK_CACHE_BYTES, canonicalReferenced)
                            deletedCache += c
                            cacheBytes += b
                        }
                        nameLower.contains("webview") || nameLower.contains("chromium") -> {
                            if (pruneWebViewCache) {
                                val (c, b) = pruneWebViewCacheDir(entry, maxWebViewCacheBytes)
                                deletedCache += c
                                cacheBytes += b
                            }
                        }
                        else -> {
                            val (c, b) = deleteRecursivelySafe(entry, canonicalReferenced)
                            deletedCache += c
                            cacheBytes += b
                        }
                    }
                }
            }

            // 3. Sweep temporary files in codeCacheDir without touching active ART/JIT lock dirs
            runCatching {
                appCtx.codeCacheDir?.listFiles()?.forEach { entry ->
                    val lower = entry.name.lowercase()
                    if (lower.startsWith("tmp") || lower.contains("media") || lower.contains("shader")) {
                        val (c, b) = deleteRecursivelySafe(entry, canonicalReferenced)
                        deletedCache += c
                        cacheBytes += b
                    }
                }
            }

            // 4. Cap Chromium/WebView disk cache folders inside app_webview/Default without touching Cookies/Storage
            if (pruneWebViewCache) {
                val dataRoot = appCtx.filesDir.parentFile
                if (dataRoot != null && dataRoot.exists()) {
                    val webViewDefault = File(dataRoot, "app_webview/Default")
                    if (webViewDefault.exists() && webViewDefault.isDirectory) {
                        val safeCacheSubdirs = listOf(
                            File(webViewDefault, "Cache"),
                            File(webViewDefault, "Code Cache"),
                            File(webViewDefault, "GPUCache"),
                            File(webViewDefault, "GrShaderCache"),
                            File(webViewDefault, "ShaderCache"),
                            File(webViewDefault, "Service Worker/CacheStorage")
                        )
                        val perDirBudget = (maxWebViewCacheBytes / 3L).coerceAtLeast(1024L * 1024L)
                        safeCacheSubdirs.forEach { cacheDir ->
                            if (cacheDir.exists() && cacheDir.isDirectory) {
                                val (c, b) = pruneWebViewCacheDir(cacheDir, perDirBudget)
                                deletedCache += c
                                cacheBytes += b
                            }
                        }
                    }
                }
            }

            CleanupReport(
                deletedAssetFiles = deletedAssets,
                deletedCacheFiles = deletedCache,
                reclaimedBytes = assetBytes + cacheBytes
            )
        } catch (_: Throwable) {
            CleanupReport()
        } finally {
            cleanupRunning.set(false)
        }
    }

    private fun sweepDirectoryForOrphans(
        dir: File,
        canonicalReferenced: Set<String>
    ): Pair<Int, Long> {
        var deleted = 0
        var bytes = 0L
        dir.listFiles()?.forEach { entry ->
            if (entry.isDirectory) {
                val (subCount, subBytes) = sweepDirectoryForOrphans(entry, canonicalReferenced)
                deleted += subCount
                bytes += subBytes
                if (entry.listFiles().isNullOrEmpty()) {
                    runCatching { entry.delete() }
                }
            } else if (entry.isFile) {
                val canonical = runCatching { entry.canonicalPath }.getOrNull()
                val forceDeleteTempTranscode = entry.name.startsWith("tmp_1080p_", ignoreCase = true) ||
                    entry.name.startsWith("tmp_", ignoreCase = true)
                val unreferenced = canonical != null && canonical !in canonicalReferenced
                if (forceDeleteTempTranscode || unreferenced) {
                    val len = entry.length().coerceAtLeast(0L)
                    if (runCatching { entry.delete() }.getOrDefault(false)) {
                        deleted++
                        bytes += len
                    }
                }
            }
        }
        return deleted to bytes
    }

    private fun isOrphanedVideoFile(file: File, canonicalReferenced: Set<String>): Boolean {
        if (!file.isFile) return false
        val ext = file.extension.lowercase()
        if (ext !in leftoverVideoExtensions) return false
        if (file.name.startsWith("tmp_", ignoreCase = true)) return true
        val canonical = runCatching { file.canonicalPath }.getOrNull() ?: return true
        return canonical !in canonicalReferenced
    }

    private fun sweepLeftoverVideoBlobs(
        dir: File,
        canonicalReferenced: Set<String>
    ): Pair<Int, Long> {
        if (!dir.exists() || !dir.isDirectory) return 0 to 0L
        var deleted = 0
        var bytes = 0L
        dir.listFiles()?.forEach { entry ->
            if (entry.isDirectory) {
                val (subC, subB) = sweepLeftoverVideoBlobs(entry, canonicalReferenced)
                deleted += subC
                bytes += subB
            } else if (isOrphanedVideoFile(entry, canonicalReferenced)) {
                val len = entry.length().coerceAtLeast(0L)
                if (runCatching { entry.delete() }.getOrDefault(false)) {
                    deleted++
                    bytes += len
                }
            }
        }
        return deleted to bytes
    }

    private fun deleteRecursivelySafe(
        target: File,
        canonicalReferenced: Set<String>
    ): Pair<Int, Long> {
        var deleted = 0
        var bytes = 0L
        if (target.isDirectory) {
            target.listFiles()?.forEach { child ->
                val (c, b) = deleteRecursivelySafe(child, canonicalReferenced)
                deleted += c
                bytes += b
            }
            if (target.listFiles().isNullOrEmpty()) {
                runCatching { target.delete() }
            }
        } else if (target.isFile) {
            val canonical = runCatching { target.canonicalPath }.getOrNull()
            if (canonical != null && canonical !in canonicalReferenced) {
                val len = target.length().coerceAtLeast(0L)
                if (runCatching { target.delete() }.getOrDefault(false)) {
                    deleted++
                    bytes += len
                }
            }
        }
        return deleted to bytes
    }

    /**
     * Prunes oldest files inside a WebView cache directory once total size exceeds [maxBytes],
     * while skipping any file/directory whose name matches protected cookie/storage names.
     */
    internal fun pruneWebViewCacheDir(
        dir: File,
        maxBytes: Long
    ): Pair<Int, Long> {
        if (!dir.exists() || !dir.isDirectory) return 0 to 0L
        val files = ArrayList<File>()
        collectPrunableWebViewFiles(dir, files)
        val totalBytes = files.sumOf { it.length().coerceAtLeast(0L) }
        if (totalBytes <= maxBytes) return 0 to 0L

        // Evict oldest files first until total size is cleanly under budget
        files.sortBy { it.lastModified() }
        var remaining = totalBytes
        var deleted = 0
        var reclaimed = 0L
        val targetBytes = (maxBytes * 0.65).toLong().coerceAtLeast(0L)
        for (file in files) {
            if (remaining <= targetBytes) break
            val len = file.length().coerceAtLeast(0L)
            if (runCatching { file.delete() }.getOrDefault(false)) {
                deleted++
                reclaimed += len
                remaining = (remaining - len).coerceAtLeast(0L)
            }
        }
        return deleted to reclaimed
    }

    private fun collectPrunableWebViewFiles(dir: File, out: MutableList<File>) {
        dir.listFiles()?.forEach { entry ->
            val lower = entry.name.lowercase()
            if (lower in protectedWebViewNames || lower.contains("cookie")) {
                return@forEach
            }
            if (entry.isDirectory) {
                collectPrunableWebViewFiles(entry, out)
            } else if (entry.isFile) {
                out.add(entry)
            }
        }
    }

    private fun pruneDirectoryToBudget(
        dir: File,
        maxBytes: Long,
        canonicalReferenced: Set<String>
    ): Pair<Int, Long> {
        if (!dir.exists() || !dir.isDirectory) return 0 to 0L
        val files = ArrayList<File>()
        fun walk(d: File) {
            d.listFiles()?.forEach { f ->
                if (f.isDirectory) walk(f) else if (f.isFile) files.add(f)
            }
        }
        walk(dir)
        val total = files.sumOf { it.length().coerceAtLeast(0L) }
        if (total <= maxBytes) return 0 to 0L
        files.sortBy { it.lastModified() }
        var remaining = total
        var deleted = 0
        var reclaimed = 0L
        val target = (maxBytes * 0.65).toLong().coerceAtLeast(0L)
        for (f in files) {
            if (remaining <= target) break
            val canonical = runCatching { f.canonicalPath }.getOrNull()
            if (canonical != null && canonical in canonicalReferenced) continue
            val len = f.length().coerceAtLeast(0L)
            if (runCatching { f.delete() }.getOrDefault(false)) {
                deleted++
                reclaimed += len
                remaining = (remaining - len).coerceAtLeast(0L)
            }
        }
        return deleted to reclaimed
    }
}
