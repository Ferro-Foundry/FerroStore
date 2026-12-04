package dev.ferrofoundry.ferrostore.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs

class IconLoader(context: Context) {

    private val density = context.resources.displayMetrics.density
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pool = Executors.newFixedThreadPool(3)

    private val cache = object : LruCache<String, Bitmap>(6 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    fun load(url: String, target: ImageView) {
        load(url, "", "", target)
    }

    fun load(url: String, appName: String, packageName: String, target: ImageView) {
        val cleanUrl = sanitizeIconUrl(url)
        val fallbackKey = "gen:${appName.trim()}:${packageName.trim()}"
        val cacheKey = cleanUrl.ifEmpty { fallbackKey }

        target.tag = cacheKey
        cache.get(cacheKey)?.let { cached ->
            target.setImageBitmap(cached)
            return
        }

        val placeholder = getOrCreateGeneratedIcon(appName, packageName)
        target.setImageBitmap(placeholder)

        if (cleanUrl.isEmpty()) {
            return
        }

        pool.execute {
            val bmp = downloadBitmap(cleanUrl)
            if (bmp != null) {
                cache.put(cleanUrl, bmp)
                mainHandler.post {
                    if (target.tag == cacheKey) {
                        target.setImageBitmap(bmp)
                    }
                }
            }
        }
    }

    fun clear() {
        cache.evictAll()
    }

    fun shutdown() {
        pool.shutdownNow()
        cache.evictAll()
    }

    /**
     * Rejects blank URLs and GitHub user profile avatars (`https://github.com/<user>.png`)
     * so developer selfies are replaced with clean typographic app icons.
     */
    private fun sanitizeIconUrl(raw: String): String {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("http")) return ""
        val lower = trimmed.lowercase(Locale.US)
        if (lower.startsWith("https://github.com/") || lower.startsWith("http://github.com/")) {
            val path = lower.substringAfter("github.com/").substringBefore('?')
            if (!path.contains('/') && path.ends_with(".png")) {
                return ""
            }
        }
        return trimmed
    }

    private fun getOrCreateGeneratedIcon(appName: String, packageName: String): Bitmap {
        val label = appName.trim().ifEmpty {
            packageName.substringAfterLast('.').replaceFirstChar { it.uppercase(Locale.US) }.ifEmpty { "App" }
        }
        val seedStr = packageName.trim().ifEmpty { label }
        val key = "gen:$label:$seedStr"
        cache.get(key)?.let { return it }

        val px = (128 * (density / 2f).coerceIn(1f, 1.5f)).toInt().coerceAtLeast(96)
        val bmp = renderTypographicAppIcon(label, seedStr, px)
        cache.put(key, bmp)
        return bmp
    }

    private fun downloadBitmap(urlStr: String): Bitmap? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 7000
                readTimeout = 10000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "FerroStoreTV/0.7")
            }
            if (conn.responseCode !in 200..299) return null
            val bytes = conn.inputStream.use { it.readBytes() }
            if (bytes.isEmpty()) return null

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            var sample = 1
            while (bounds.outWidth / sample > 160 || bounds.outHeight / sample > 160) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (_: Throwable) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    companion object {
        // Curated dark-glass icon gradients (Top -> Bottom) matching the Aerial Views aesthetic
        private val PALETTES = arrayOf(
            intArrayOf(0xFF2D4150.toInt(), 0xFF17232C.toInt()), // Teal Slate (Aerial Views)
            intArrayOf(0xFF2B3552.toInt(), 0xFF151B2B.toInt()), // Indigo Midnight
            intArrayOf(0xFF234039.toInt(), 0xFF12221E.toInt()), // Deep Emerald
            intArrayOf(0xFF3E2B4A.toInt(), 0xFF201526.toInt()), // Plum Glass
            intArrayOf(0xFF243B52.toInt(), 0xFF121F2C.toInt()), // Cobalt Steel
            intArrayOf(0xFF473525.toInt(), 0xFF241B12.toInt()), // Warm Bronze
            intArrayOf(0xFF322A4D.toInt(), 0xFF191529.toInt()), // Violet Dusk
            intArrayOf(0xFF284247.toInt(), 0xFF142226.toInt())  // Deep Cyan Slate
        )

        fun renderTypographicAppIcon(appName: String, seed: String, sizePx: Int): Bitmap {
            val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            val w = sizePx.toFloat()
            val h = sizePx.toFloat()

            val paletteIdx = if (appName.equals("Aerial Views", ignoreCase = true)) {
                0
            } else {
                abs(seed.hashCode()) % PALETTES.size
            }
            val colors = PALETTES[paletteIdx]

            // 1. Rich vertical dark-glass gradient fill
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = LinearGradient(0f, 0f, 0f, h, colors[0], colors[1], Shader.TileMode.CLAMP)
            }
            canvas.drawRect(0f, 0f, w, h, bgPaint)

            // 2. Subtle top-left liquid-glass sheen
            val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = RadialGradient(
                    w * 0.25f,
                    h * 0.15f,
                    w * 0.85f,
                    0x28FFFFFF,
                    0x00FFFFFF,
                    Shader.TileMode.CLAMP
                )
            }
            canvas.drawRect(0f, 0f, w, h, sheenPaint)

            // 3. Crisp 2-line typographic title (e.g., "Aerial" / "Views") or bold monogram
            val lines = extractIconLines(appName)
            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFFF4F7FB.toInt()
                textAlign = Paint.Align.CENTER
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setShadowLayer(w * 0.03f, 0f, w * 0.015f, 0x55000000)
            }

            val maxTextWidth = w * 0.78f
            val textBounds = Rect()

            if (lines.size >= 2) {
                var textSize = w * 0.215f
                textPaint.textSize = textSize
                val widest = maxOf(
                    textPaint.measureText(lines[0]),
                    textPaint.measureText(lines[1])
                )
                if (widest > maxTextWidth && widest > 0f) {
                    textSize *= (maxTextWidth / widest)
                    textPaint.textSize = textSize
                }
                val lineHeight = textSize * 1.16f
                val centerY = h * 0.50f
                val fm = textPaint.fontMetrics
                val baselineAdjust = -(fm.ascent + fm.descent) * 0.5f

                canvas.drawText(lines[0], w * 0.50f, centerY - lineHeight * 0.5f + baselineAdjust, textPaint)
                canvas.drawText(lines[1], w * 0.50f, centerY + lineHeight * 0.5f + baselineAdjust, textPaint)
            } else {
                val single = lines.firstOrNull().orEmpty().ifEmpty { "APP" }
                var textSize = if (single.length <= 3) w * 0.30f else w * 0.22f
                textPaint.textSize = textSize
                val measured = textPaint.measureText(single)
                if (measured > maxTextWidth && measured > 0f) {
                    textSize *= (maxTextWidth / measured)
                    textPaint.textSize = textSize
                }
                textPaint.getTextBounds(single, 0, single.length, textBounds)
                val fm = textPaint.fontMetrics
                val baselineY = h * 0.50f - (fm.ascent + fm.descent) * 0.5f
                canvas.drawText(single, w * 0.50f, baselineY, textPaint)
            }

            // 4. Subtle inner glass rim highlight
            val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = (w * 0.018f).coerceAtLeast(1.5f)
                color = 0x26FFFFFF
            }
            val inset = rimPaint.strokeWidth * 0.5f
            canvas.drawRoundRect(RectF(inset, inset, w - inset, h - inset), w * 0.22f, h * 0.22f, rimPaint)

            return bmp
        }

        private fun extractIconLines(rawName: String): List<String> {
            val cleaned = rawName
                .replace(Regex("\\(.*?\\)"), "")
                .replace("for Android TV", "", ignoreCase = true)
                .replace("Services Core", "", ignoreCase = true)
                .trim()

            val words = cleaned.split(Regex("[\\s._-]+")).filter { it.isNotBlank() }
            if (words.size >= 2) {
                val w1 = words[0].take(9)
                val w2 = words[1].take(9)
                return listOf(w1, w2)
            }
            val single = words.firstOrNull().orEmpty()
            // Split CamelCase words like "SmartTube" -> ["Smart", "Tube"] or "LocalSend" -> ["Local", "Send"]
            val camelParts = single.split(Regex("(?<=[a-z])(?=[A-Z])")).filter { it.isNotBlank() }
            if (camelParts.size >= 2) {
                return listOf(camelParts[0].take(9), camelParts[1].take(9))
            }
            if (single.length <= 8) {
                return listOf(single)
            }
            // Crisp 3-letter monogram for long single-word names (e.g., "Obtainium" -> "OBT")
            return listOf(single.take(3).uppercase(Locale.US))
        }
    }
}
