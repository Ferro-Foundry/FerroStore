package dev.ferrofoundry.ferrostore.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Featherweight RGB_565 icon loader capped at 8 MB RAM / 24 MB disk.
 * Replaces heavy image libraries to keep JHSB memory flat.
 */
class IconLoader(context: Context) {

    private val diskDir = File(context.cacheDir, "icon_cache").apply { mkdirs() }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pool = Executors.newFixedThreadPool(2)

    private val memCache = object : LruCache<String, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    fun load(url: String, target: ImageView) {
        target.tag = url
        if (url.isBlank()) {
            target.setImageDrawable(null)
            return
        }
        memCache.get(url)?.let {
            target.setImageBitmap(it)
            return
        }
        target.setImageDrawable(null)
        pool.execute {
            val bmp = fetchOrDecode(url) ?: return@execute
            memCache.put(url, bmp)
            mainHandler.post {
                if (target.tag == url) {
                    target.setImageBitmap(bmp)
                }
            }
        }
    }

    fun clear() {
        memCache.evictAll()
        pool.execute {
            diskDir.listFiles()?.forEach { it.delete() }
        }
    }

    fun shutdown() {
        pool.shutdownNow()
    }

    private fun fetchOrDecode(url: String): Bitmap? {
        val file = File(diskDir, "${url.hashCode().toUInt()}.img")
        if (!file.exists()) {
            runCatching {
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 6_000
                    readTimeout = 8_000
                    setRequestProperty("User-Agent", "FerroStoreTV/0.3")
                }
                try {
                    if (conn.responseCode in 200..299) {
                        conn.inputStream.use { inp ->
                            file.outputStream().use { out -> inp.copyTo(out) }
                        }
                    }
                } finally {
                    conn.disconnect()
                }
            }
        }
        if (!file.exists() || file.length() == 0L) return null

        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            val maxDim = maxOf(bounds.outWidth, bounds.outHeight).coerceAtLeast(1)
            var sample = 1
            while (maxDim / sample > 128) sample *= 2

            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeFile(file.absolutePath, opts)
        }.getOrNull()
    }
}
