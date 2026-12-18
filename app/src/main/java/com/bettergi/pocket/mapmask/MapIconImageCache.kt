package com.bettergi.pocket.mapmask

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * 地图点位图标与详情图片缓存（内存 LRU + 磁盘缓存），下载完成后通知画布重绘。
 * 来源：BGI `ViewModel/MapIconImageCache.cs`。
 */
class MapIconImageCache(cacheRoot: File, private val api: MapMaskApiClient) {
    constructor(context: Context, api: MapMaskApiClient) : this(File(context.cacheDir, "map_mask/images"), api)

    private val iconDir = File(cacheRoot, "icons").apply { mkdirs() }
    private val detailDir = File(cacheRoot, "details").apply { mkdirs() }
    private val executor = Executors.newFixedThreadPool(4)
    private val inflight = ConcurrentHashMap.newKeySet<String>()
    private val listeners = CopyOnWriteArrayList<(String) -> Unit>()

    private val memoryCache = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    fun addListener(listener: (String) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (String) -> Unit) {
        listeners.remove(listener)
    }

    fun tryGetIcon(url: String): Bitmap? {
        if (url.isBlank()) return null
        return memoryCache.get(url)
    }

    fun requestIcon(url: String) {
        if (url.isBlank() || memoryCache.get(url) != null) return
        if (!inflight.add(url)) return
        executor.execute {
            try {
                val bitmap = loadBitmap(url, iconDir, maxDim = 128)
                if (bitmap != null) {
                    memoryCache.put(url, bitmap)
                    listeners.forEach { it(url) }
                }
            } catch (_: Exception) {
            } finally {
                inflight.remove(url)
            }
        }
    }

    fun loadDetailBitmapBlocking(url: String): Bitmap? {
        if (url.isBlank()) return null
        return loadBitmap(url, detailDir, maxDim = 960)
    }

    fun release() {
        executor.shutdownNow()
        listeners.clear()
        memoryCache.evictAll()
    }

    private fun loadBitmap(url: String, dir: File, maxDim: Int): Bitmap? {
        val file = File(dir, sha256(url) + ".bin")
        val bytes = if (file.isFile && file.length() > 0L) {
            file.readBytes()
        } else {
            val downloaded = api.httpGetBytes(url)
            if (downloaded.isNotEmpty()) {
                try { file.writeBytes(downloaded) } catch (_: Exception) {}
            }
            downloaded
        }
        if (bytes.isEmpty()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val sampleSize = computeSampleSize(bounds.outWidth, bounds.outHeight, maxDim)
        val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    private fun computeSampleSize(w: Int, h: Int, maxDim: Int): Int {
        var sample = 1
        if (w <= 0 || h <= 0) return 1
        while (w / sample > maxDim * 2 || h / sample > maxDim * 2) {
            sample *= 2
        }
        return sample
    }

    private fun sha256(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
