package dev.ferrofoundry.ferrostore.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.abs

class IconLoader(context: Context) {

    private val density = context.resources.displayMetrics.density
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pool = Executors.newFixedThreadPool(3)
    private val resolvedRepoUrls = ConcurrentHashMap<String, String>()
    private val diskDir = File(context.cacheDir, "ferro_icons").apply { mkdirs() }
    private val urlCachePrefs = context.getSharedPreferences("ferro_icon_urls", Context.MODE_PRIVATE)

    private val cache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    fun load(url: String, target: ImageView) {
        load(url, "", "", "", target)
    }

    fun load(url: String, appName: String, packageName: String, target: ImageView) {
        load(url, appName, packageName, "", target)
    }

    fun load(
        url: String,
        appName: String,
        packageName: String,
        repoName: String,
        target: ImageView
    ) {
        val trimmedUrl = url.trim()
        val directUrl = when {
            trimmedUrl.startsWith("//") -> "https:$trimmedUrl"
            trimmedUrl.startsWith("http") -> trimmedUrl
            else -> ""
        }
        val cleanRepo = normalizeGitHubRepo(repoName)
        val cacheKey = when {
            directUrl.isNotEmpty() -> directUrl
            cleanRepo.isNotEmpty() -> "repo:$cleanRepo"
            else -> "gen:${appName.trim()}:${packageName.trim()}"
        }

        target.tag = cacheKey
        cache.get(cacheKey)?.let { cached ->
            target.setImageBitmap(cached)
            return
        }

        val placeholder = getOrCreateGeneratedIcon(appName, packageName)
        target.setImageBitmap(placeholder)

        if (directUrl.isEmpty() && cleanRepo.isEmpty()) {
            return
        }

        pool.execute {
            if (target.tag != cacheKey) return@execute
            val bmp = loadFromDiskCache(cacheKey) ?: run {
                val fetched = if (directUrl.isNotEmpty()) {
                    downloadBitmap(directUrl) ?: resolveGitHubRepoIcon(cleanRepo)
                } else {
                    resolveGitHubRepoIcon(cleanRepo)
                }
                if (fetched != null) saveToDiskCache(cacheKey, fetched)
                fetched
            }

            if (bmp != null) {
                cache.put(cacheKey, bmp)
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
        resolvedRepoUrls.clear()
        urlCachePrefs.edit().clear().apply()
        diskDir.listFiles()?.forEach { it.delete() }
    }

    fun shutdown() {
        pool.shutdownNow()
        cache.evictAll()
        resolvedRepoUrls.clear()
    }

    private fun diskFileFor(key: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { "%02x".format(it) }.take(32)
        return File(diskDir, "$hex.png")
    }

    private fun loadFromDiskCache(key: String): Bitmap? {
        return runCatching {
            val f = diskFileFor(key)
            if (!f.exists() || f.length() <= 0L) return null
            BitmapFactory.decodeFile(f.absolutePath)
        }.getOrNull()
    }

    private fun saveToDiskCache(key: String, bmp: Bitmap) {
        runCatching {
            val f = diskFileFor(key)
            f.outputStream().use { out ->
                bmp.compress(Bitmap.CompressFormat.PNG, 92, out)
            }
        }
    }

    private fun normalizeGitHubRepo(raw: String): String {
        val t = raw.trim().removePrefix("https://github.com/").removePrefix("github:").trim('/')
        if (t.isEmpty() || t.startsWith("gitlab:") || t.startsWith("codeberg:") || !t.contains('/')) {
            return ""
        }
        val parts = t.split('/')
        return if (parts.size >= 2) "${parts[0]}/${parts[1]}" else ""
    }

    private fun resolveGitHubRepoIcon(ownerRepo: String): Bitmap? {
        if (ownerRepo.isEmpty()) return null

        val memCached = resolvedRepoUrls[ownerRepo] ?: urlCachePrefs.getString(ownerRepo, null)
        if (memCached != null) {
            resolvedRepoUrls[ownerRepo] = memCached
            return if (memCached == "NONE") null else downloadBitmap(memCached)
        }

        val owner = ownerRepo.substringBefore('/')
        val candidates = listOf(
            "https://raw.githubusercontent.com/$ownerRepo/HEAD/fastlane/metadata/android/en-US/images/icon.png",
            "https://raw.githubusercontent.com/$ownerRepo/HEAD/metadata/android/en-US/images/icon.png",
            "https://raw.githubusercontent.com/$ownerRepo/HEAD/metadata/en-US/images/icon.png",
            "https://raw.githubusercontent.com/$ownerRepo/HEAD/app/src/main/res/mipmap-xxxhdpi/ic_launcher.png",
            "https://raw.githubusercontent.com/$ownerRepo/HEAD/app/src/main/res/mipmap-xxhdpi/ic_launcher.png",
            "https://raw.githubusercontent.com/$ownerRepo/HEAD/app/src/main/res/mipmap-xhdpi/ic_launcher.png",
            "https://raw.githubusercontent.com/$ownerRepo/HEAD/app/src/main/res/mipmap-xxxhdpi/ic_launcher.webp",
            "https://raw.githubusercontent.com/$ownerRepo/HEAD/app/src/main/ic_launcher-playstore.png",
            "https://raw.githubusercontent.com/$ownerRepo/HEAD/smarttubetv/src/main/res/mipmap-xxxhdpi/ic_launcher.png",
            "https://raw.githubusercontent.com/$ownerRepo/HEAD/assets/icon.png",
            "https://raw.githubusercontent.com/$ownerRepo/HEAD/icon.png"
        )

        for (candidate in candidates) {
            val bmp = downloadBitmap(candidate)
            if (bmp != null) {
                resolvedRepoUrls[ownerRepo] = candidate
                urlCachePrefs.edit().putString(ownerRepo, candidate).apply()
                return bmp
            }
        }

        // Fallback: if the repo owner is a GitHub Organization (e.g. NuvioMedia, jellyfin, localsend, microg),
        // use the Organization logo; if it's a personal User account (selfie), keep typographic squircle.
        if (isGitHubOrganization(owner)) {
            val orgAvatar = "https://github.com/$owner.png?size=128"
            val bmp = downloadBitmap(orgAvatar)
            if (bmp != null) {
                resolvedRepoUrls[ownerRepo] = orgAvatar
                urlCachePrefs.edit().putString(ownerRepo, orgAvatar).apply()
                return bmp
            }
        }

        resolvedRepoUrls[ownerRepo] = "NONE"
        urlCachePrefs.edit().putString(ownerRepo, "NONE").apply()
        return null
    }

    private fun isGitHubOrganization(owner: String): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("https://api.github.com/users/$owner").openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 6000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "FerroStoreTV/0.7")
            }
            if (conn.responseCode !in 200..299) return false
            val json = conn.inputStream.bufferedReader().use { it.readText() }
            JSONObject(json).optString("type").equals("Organization", ignoreCase = true)
        } catch (_: Throwable) {
            false
        } finally {
            conn?.disconnect()
        }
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
                connectTimeout = 6000
                readTimeout = 8000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "FerroStoreTV/0.7")
            }
            if (conn.responseCode !in 200..299) return null
            val bytes = conn.inputStream.use { stream ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                var total = 0
                while (total < 2 * 1024 * 1024) {
                    val n = stream.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    total += n
                }
                out.toByteArray()
            }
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
        private val PALETTES = arrayOf(
            intArrayOf(0xFF2D4150.toInt(), 0xFF17232C.toInt()),
            intArrayOf(0xFF2B3552.toInt(), 0xFF151B2B.toInt()),
            intArrayOf(0xFF234039.toInt(), 0xFF12221E.toInt()),
            intArrayOf(0xFF3E2B4A.toInt(), 0xFF201526.toInt()),
            intArrayOf(0xFF243B52.toInt(), 0xFF121F2C.toInt()),
            intArrayOf(0xFF473525.toInt(), 0xFF241B12.toInt()),
            intArrayOf(0xFF322A4D.toInt(), 0xFF191529.toInt()),
            intArrayOf(0xFF284247.toInt(), 0xFF142226.toInt())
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

            val corner = w * 0.22f
            val fullRect = RectF(0f, 0f, w, h)
            val clipPath = Path().apply {
                addRoundRect(fullRect, corner, corner, Path.Direction.CW)
            }
            canvas.save()
            canvas.clipPath(clipPath)

            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = LinearGradient(0f, 0f, 0f, h, colors[0], colors[1], Shader.TileMode.CLAMP)
            }
            canvas.drawRoundRect(fullRect, corner, corner, bgPaint)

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
            canvas.drawRect(fullRect, sheenPaint)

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

            val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = (w * 0.018f).coerceAtLeast(1.5f)
                color = 0x26FFFFFF
            }
            val inset = rimPaint.strokeWidth * 0.5f
            canvas.drawRoundRect(RectF(inset, inset, w - inset, h - inset), corner, corner, rimPaint)
            canvas.restore()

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
                return listOf(words[0].take(9), words[1].take(9))
            }
            val single = words.firstOrNull().orEmpty()
            val camelParts = single.split(Regex("(?<=[a-z])(?=[A-Z])")).filter { it.isNotBlank() }
            if (camelParts.size >= 2) {
                return listOf(camelParts[0].take(9), camelParts[1].take(9))
            }
            if (single.length <= 8) {
                return listOf(single)
            }
            return listOf(single.take(3).uppercase(Locale.US))
        }
    }
}
