package com.craftglass.mcserver.modpack

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.widget.ImageView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * Lightweight OkHttp + in-memory [LruCache] + disk cache image loader for modpack icons.
 * Avoids heavy external image libraries while supporting China mirror fallback and
 * safe RecyclerView tag matching to prevent flickering on recycled views.
 */
class IconDiskCache(
    cacheRootDir: File,
    private val httpClient: OkHttpClient = HttpHelper.defaultHttpClient(),
    private val endpoints: MirrorEndpointResolver = MirrorEndpointResolver(),
    maxMemoryCacheKb: Int = defaultMemoryCacheKb(),
) {

    private val diskDir: File = File(cacheRootDir, "modpack_icons").apply { mkdirs() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val memoryCache = object : LruCache<String, Bitmap>(maxMemoryCacheKb.coerceAtLeast(1024)) {
        override fun sizeOf(key: String, bitmap: Bitmap): Int =
            (bitmap.byteCount / 1024).coerceAtLeast(1)
    }

    /**
     * Asynchronously loads [url] into [imageView] with memory + disk caching and mirror fallback.
     * Uses view tagging to guarantee recycled views never display stale icons.
     */
    fun loadInto(
        imageView: ImageView,
        url: String?,
        useMirror: Boolean = true,
        placeholderResId: Int? = null,
        targetSizePx: Int = 128,
    ) {
        val normalizedUrl = url?.trim().orEmpty()
        imageView.tag = normalizedUrl

        if (normalizedUrl.isEmpty()) {
            if (placeholderResId != null) {
                imageView.setImageResource(placeholderResId)
            } else {
                imageView.setImageDrawable(null)
            }
            return
        }

        val cacheKey = cacheKey(normalizedUrl, targetSizePx)
        memoryCache.get(cacheKey)?.let { cached ->
            if (!cached.isRecycled) {
                imageView.setImageBitmap(cached)
                return
            }
        }

        if (placeholderResId != null) {
            imageView.setImageResource(placeholderResId)
        } else {
            imageView.setImageDrawable(null)
        }

        scope.launch {
            val bitmap = loadBitmap(normalizedUrl, useMirror, targetSizePx)
            if (bitmap != null && !bitmap.isRecycled) {
                withContext(Dispatchers.Main) {
                    if (imageView.tag == normalizedUrl) {
                        imageView.setImageBitmap(bitmap)
                    }
                }
            }
        }
    }

    suspend fun loadBitmap(
        url: String,
        useMirror: Boolean = true,
        targetSizePx: Int = 128,
    ): Bitmap? = withContext(Dispatchers.IO) {
        val normalizedUrl = url.trim()
        if (normalizedUrl.isEmpty()) return@withContext null

        val key = cacheKey(normalizedUrl, targetSizePx)
        memoryCache.get(key)?.takeIf { !it.isRecycled }?.let { return@withContext it }

        val diskFile = File(diskDir, "${sha256Hex(normalizedUrl)}.img")
        if (diskFile.isFile && diskFile.length() > 0L) {
            decodeSampledBitmap(diskFile, targetSizePx)?.let { bmp ->
                memoryCache.put(key, bmp)
                return@withContext bmp
            }
            diskFile.delete()
        }

        val candidates = endpoints.resolveDownloadCandidates(listOf(normalizedUrl), useMirror)
        for (candidate in candidates) {
            val downloaded = runCatching {
                val request = Request.Builder()
                    .url(candidate)
                    .header("User-Agent", HttpHelper.USER_AGENT)
                    .get()
                    .build()
                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@use null
                    val bytes = response.body?.bytes() ?: return@use null
                    if (bytes.isEmpty()) return@use null
                    val tmpFile = File(diskDir, "${diskFile.name}.tmp")
                    FileOutputStream(tmpFile).use { it.write(bytes) }
                    if (!tmpFile.renameTo(diskFile)) {
                        tmpFile.copyTo(diskFile, overwrite = true)
                        tmpFile.delete()
                    }
                    decodeSampledBitmap(diskFile, targetSizePx)
                }
            }.getOrNull()

            if (downloaded != null) {
                memoryCache.put(key, downloaded)
                return@withContext downloaded
            }
        }
        null
    }

    fun clearMemoryCache() {
        memoryCache.evictAll()
    }

    fun clearDiskCache() {
        diskDir.listFiles()?.forEach { it.delete() }
    }

    private fun decodeSampledBitmap(file: File, targetSizePx: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var inSampleSize = 1
        if (targetSizePx > 0) {
            val halfW = bounds.outWidth / 2
            val halfH = bounds.outHeight / 2
            while ((halfW / inSampleSize) >= targetSizePx && (halfH / inSampleSize) >= targetSizePx) {
                inSampleSize *= 2
            }
        }
        val decodeOptions = BitmapFactory.Options().apply {
            this.inSampleSize = inSampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeFile(file.absolutePath, decodeOptions)
    }

    private fun cacheKey(url: String, targetSizePx: Int): String = "$url#$targetSizePx"

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(String.format("%02x", b.toInt() and 0xFF))
        }
        return sb.toString()
    }

    companion object {
        private fun defaultMemoryCacheKb(): Int {
            val maxKb = (Runtime.getRuntime().maxMemory() / 1024L).toInt()
            return (maxKb / 12).coerceIn(2 * 1024, 12 * 1024)
        }
    }
}
