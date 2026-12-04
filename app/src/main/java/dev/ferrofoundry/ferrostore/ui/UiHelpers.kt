package dev.ferrofoundry.ferrostore.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import dev.ferrofoundry.ferrostore.model.InstalledAppInfo
import dev.ferrofoundry.ferrostore.model.StoreApp
import dev.ferrofoundry.ferrostore.model.TvCompatTier
import java.util.Locale

object FerroPalette {
    const val BG = 0xFF0E1015.toInt()
    const val RAIL = 0xFF0A0C10.toInt()
    const val CARD_IDLE = 0xFF151821.toInt()
    const val CARD_FOCUS = 0xFF1A1E29.toInt()
    const val HERO_TOP = 0xFF161922.toInt()
    const val HERO_BOTTOM = 0xFF11141C.toInt()
    const val PILL_IDLE = 0xFF1C202B.toInt()
    const val PILL_FOCUS = 0xFF252A38.toInt()
    const val STROKE_SUBTLE = 0x26FFFFFF.toInt()
    const val STROKE_CARD = 0x1FFFFFFF.toInt()
    const val ACCENT = 0xFFFF6B35.toInt()
    const val ACCENT_GLOW = 0xFFFF8252.toInt()
    const val GREEN = 0xFF3FB950.toInt()
    const val BLUE = 0xFF58A6FF.toInt()
    const val AMBER = 0xFFE3B341.toInt()
    const val TEXT = 0xFFF3F5F8.toInt()
    const val TEXT_SUB = 0xFF9BA3B2.toInt()
    const val MUTED = 0xFF727A8A.toInt()
}

object FerroType {
    val DISPLAY: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    val BRAND: Typeface = Typeface.create("sans-serif-bold", Typeface.NORMAL)
    val BODY: Typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    val LABEL: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    val MONO: Typeface = Typeface.MONOSPACE
}

enum class NavIconKind {
    HOME, SEARCH, UPDATES, INSTALLED, SOURCES, SETUP
}

class NavVectorDrawable(
    private val kind: NavIconKind,
    private var tintColor: Int,
    private val sizePx: Int
) : Drawable() {

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = (sizePx * 0.085f).coerceAtLeast(2f)
        color = tintColor
    }

    fun setTintColor(color: Int) {
        if (tintColor != color) {
            tintColor = color
            strokePaint.color = color
            invalidateSelf()
        }
    }

    override fun getIntrinsicWidth(): Int = sizePx
    override fun getIntrinsicHeight(): Int = sizePx

    override fun draw(canvas: Canvas) {
        val w = bounds.width().takeIf { it > 0 }?.toFloat() ?: sizePx.toFloat()
        val h = bounds.height().takeIf { it > 0 }?.toFloat() ?: sizePx.toFloat()
        val p = Path()

        when (kind) {
            NavIconKind.HOME -> {
                p.moveTo(w * 0.16f, h * 0.48f)
                p.lineTo(w * 0.50f, h * 0.18f)
                p.lineTo(w * 0.84f, h * 0.48f)
                p.moveTo(w * 0.26f, h * 0.42f)
                p.lineTo(w * 0.26f, h * 0.82f)
                p.lineTo(w * 0.74f, h * 0.82f)
                p.lineTo(w * 0.74f, h * 0.42f)
            }
            NavIconKind.SEARCH -> {
                canvas.drawCircle(w * 0.45f, h * 0.45f, w * 0.26f, strokePaint)
                p.moveTo(w * 0.64f, h * 0.64f)
                p.lineTo(w * 0.83f, h * 0.83f)
            }
            NavIconKind.UPDATES -> {
                val oval = RectF(w * 0.20f, h * 0.20f, w * 0.80f, h * 0.80f)
                p.addArc(oval, -45f, 250f)
                p.moveTo(w * 0.68f, h * 0.18f)
                p.lineTo(w * 0.82f, h * 0.30f)
                p.lineTo(w * 0.66f, h * 0.36f)
            }
            NavIconKind.INSTALLED -> {
                p.moveTo(w * 0.50f, h * 0.18f)
                p.lineTo(w * 0.50f, h * 0.62f)
                p.moveTo(w * 0.34f, h * 0.47f)
                p.lineTo(w * 0.50f, h * 0.63f)
                p.lineTo(w * 0.66f, h * 0.47f)
                p.moveTo(w * 0.20f, h * 0.66f)
                p.lineTo(w * 0.20f, h * 0.80f)
                p.lineTo(w * 0.80f, h * 0.80f)
                p.lineTo(w * 0.80f, h * 0.66f)
            }
            NavIconKind.SOURCES -> {
                p.moveTo(w * 0.16f, h * 0.28f)
                p.lineTo(w * 0.42f, h * 0.28f)
                p.lineTo(w * 0.50f, h * 0.36f)
                p.lineTo(w * 0.84f, h * 0.36f)
                p.lineTo(w * 0.84f, h * 0.76f)
                p.lineTo(w * 0.16f, h * 0.76f)
                p.close()
            }
            NavIconKind.SETUP -> {
                canvas.drawCircle(w * 0.50f, h * 0.50f, w * 0.16f, strokePaint)
                for (i in 0 until 8) {
                    val angle = Math.toRadians(i * 45.0)
                    val cos = Math.cos(angle).toFloat()
                    val sin = Math.sin(angle).toFloat()
                    p.moveTo(w * 0.50f + cos * w * 0.25f, h * 0.50f + sin * h * 0.25f)
                    p.lineTo(w * 0.50f + cos * w * 0.35f, h * 0.50f + sin * h * 0.35f)
                }
            }
        }
        canvas.drawPath(p, strokePaint)
    }

    override fun setAlpha(alpha: Int) {
        strokePaint.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        strokePaint.colorFilter = colorFilter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

private val FOCUS_INTERPOLATOR = DecelerateInterpolator(1.6f)

fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

/**
 * Computes exact card width so 3 full cards fit cleanly inside the right workspace
 * with zero horizontal clipping on the 3rd card.
 */
fun Context.computeThreeColumnCardWidth(): Int {
    val screenW = resources.displayMetrics.widthPixels
    val railW = dp(216)
    val workspaceHorizontalPad = dp(26) * 2
    val gridPad = dp(6) * 2
    val cardMargins = dp(6) * 6
    val available = (screenW - railW - workspaceHorizontalPad - gridPad - cardMargins).coerceAtLeast(dp(520))
    return available / 3
}

fun makeGlassSurface(
    topColor: Int,
    bottomColor: Int,
    strokeColor: Int,
    strokePx: Int,
    radiusPx: Float
): GradientDrawable {
    return GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(topColor, bottomColor)).apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = radiusPx
        if (strokePx > 0) setStroke(strokePx, strokeColor)
    }
}

fun makeLiquidGlassDrawable(
    context: Context,
    idleTop: Int = FerroPalette.CARD_IDLE,
    idleBottom: Int = FerroPalette.CARD_IDLE,
    focusTop: Int = FerroPalette.CARD_FOCUS,
    focusBottom: Int = FerroPalette.CARD_FOCUS,
    idleBorder: Int = FerroPalette.STROKE_CARD,
    focusBorder: Int = FerroPalette.ACCENT,
    radiusDp: Int = 16
): StateListDrawable {
    val rad = context.dp(radiusDp).toFloat()
    val focused = makeGlassSurface(focusTop, focusBottom, focusBorder, context.dp(2), rad)
    val idle = makeGlassSurface(idleTop, idleBottom, idleBorder, context.dp(1), rad)
    return StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), focused)
        addState(intArrayOf(android.R.attr.state_pressed), focused)
        addState(intArrayOf(), idle)
    }
}

fun View.attachTvFocusAnimation(scaleUp: Float = 1.015f, onFocusExtra: ((Boolean) -> Unit)? = null) {
    isFocusable = true
    isClickable = true
    setOnFocusChangeListener { v, hasFocus ->
        val scale = if (hasFocus) scaleUp else 1.0f
        v.animate().cancel()
        v.animate()
            .scaleX(scale)
            .scaleY(scale)
            .translationZ(if (hasFocus) 8f else 0f)
            .setDuration(100L)
            .setInterpolator(FOCUS_INTERPOLATOR)
            .start()
        onFocusExtra?.invoke(hasFocus)
    }
}

fun makeTvButton(
    context: Context,
    label: String,
    primary: Boolean = false,
    onClick: () -> Unit
): TextView {
    val idleTop = if (primary) FerroPalette.ACCENT else FerroPalette.PILL_IDLE
    val idleBottom = if (primary) FerroPalette.ACCENT else FerroPalette.PILL_IDLE
    val focusTop = if (primary) FerroPalette.ACCENT_GLOW else FerroPalette.ACCENT
    val focusBottom = if (primary) FerroPalette.ACCENT_GLOW else FerroPalette.ACCENT
    val idleText = if (primary) Color.WHITE else FerroPalette.TEXT

    return TextView(context).apply {
        text = label
        textSize = 12.5f
        typeface = FerroType.LABEL
        letterSpacing = 0.01f
        setTextColor(idleText)
        gravity = Gravity.CENTER
        setPadding(context.dp(18), context.dp(8), context.dp(18), context.dp(8))
        background = makeLiquidGlassDrawable(
            context = context,
            idleTop = idleTop,
            idleBottom = idleBottom,
            focusTop = focusTop,
            focusBottom = focusBottom,
            idleBorder = if (primary) Color.TRANSPARENT else FerroPalette.STROKE_SUBTLE,
            focusBorder = 0xAAFFFFFF.toInt(),
            radiusDp = 999
        )
        attachTvFocusAnimation(1.02f) { focused ->
            setTextColor(if (focused || primary) Color.WHITE else FerroPalette.TEXT)
        }
        setOnClickListener { onClick() }
    }
}

fun makeTvEditText(context: Context, hintText: String, initial: String = ""): EditText {
    return EditText(context).apply {
        setText(initial)
        hint = hintText
        typeface = FerroType.BODY
        setTextColor(FerroPalette.TEXT)
        setHintTextColor(FerroPalette.MUTED)
        textSize = 13f
        isSingleLine = true
        imeOptions = EditorInfo.IME_ACTION_SEARCH
        setPadding(context.dp(16), context.dp(10), context.dp(16), context.dp(10))
        background = makeLiquidGlassDrawable(
            context = context,
            idleTop = 0xFF141720.toInt(),
            idleBottom = 0xFF141720.toInt(),
            focusTop = 0xFF1A1E29.toInt(),
            focusBottom = 0xFF1A1E29.toInt(),
            idleBorder = FerroPalette.STROKE_SUBTLE,
            focusBorder = FerroPalette.ACCENT,
            radiusDp = 999
        )
    }
}

fun makeBadgeView(context: Context, label: String, color: Int): TextView {
    return TextView(context).apply {
        text = label
        textSize = 10f
        typeface = FerroType.LABEL
        letterSpacing = 0.02f
        setTextColor(color)
        setPadding(context.dp(9), context.dp(3), context.dp(9), context.dp(3))
        val bg = Color.argb(38, Color.red(color), Color.green(color), Color.blue(color))
        val stroke = Color.argb(80, Color.red(color), Color.green(color), Color.blue(color))
        background = makeGlassSurface(bg, bg, stroke, context.dp(1), context.dp(999).toFloat())
    }
}

fun compatColor(tier: TvCompatTier): Int = when (tier) {
    TvCompatTier.TV_NATIVE -> FerroPalette.GREEN
    TvCompatTier.TV_COMPATIBLE -> FerroPalette.GREEN
    TvCompatTier.TOUCH_MOUSE -> FerroPalette.GREEN
}

fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return ""
    val kb = bytes / 1024.0
    if (kb < 1024.0) return "${kb.toInt()} KB"
    return String.format(Locale.US, "%.1f MB", kb / 1024.0)
}

class AppCardAdapter(
    private val context: Context,
    private val iconLoader: IconLoader,
    private val cardWidthPx: Int,
    private val onSelect: (StoreApp) -> Unit,
    private val onQuickInstall: ((StoreApp) -> Unit)? = null,
    private val installedResolver: ((StoreApp) -> InstalledAppInfo?)? = null,
    private val updateChecker: ((StoreApp, InstalledAppInfo?) -> Boolean)? = null
) : RecyclerView.Adapter<AppCardAdapter.Holder>() {

    private var items: List<StoreApp> = emptyList()
    private var installedMap: Map<String, InstalledAppInfo> = emptyMap()

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long {
        val app = items[position]
        return "${app.source.name}:${app.packageName}".hashCode().toLong()
    }

    fun submit(apps: List<StoreApp>, installed: Map<String, InstalledAppInfo>) {
        val oldItems = items
        val oldInstalled = installedMap
        if (oldItems.isEmpty() || apps.isEmpty()) {
            items = apps
            installedMap = installed
            notifyDataSetChanged()
            return
        }
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = oldItems.size
            override fun getNewListSize(): Int = apps.size
            override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean {
                val o = oldItems[oldPos]
                val n = apps[newPos]
                return o.source == n.source && o.packageName == n.packageName
            }
            override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean {
                val o = oldItems[oldPos]
                val n = apps[newPos]
                val instSame = if (o.packageName.startsWith("obt.") && oldInstalled != installed) {
                    false
                } else {
                    oldInstalled[o.packageName] == installed[n.packageName]
                }
                return o == n && instSame
            }
        }, false)
        items = apps
        installedMap = installed
        diff.dispatchUpdatesTo(this)
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            layoutParams = RecyclerView.LayoutParams(cardWidthPx, context.dp(158)).apply {
                setMargins(context.dp(6), context.dp(6), context.dp(6), context.dp(6))
            }
            setPadding(context.dp(14), context.dp(13), context.dp(14), context.dp(12))
            background = makeLiquidGlassDrawable(context, radiusDp = 16)
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val iconView = ImageView(context).apply {
            layoutParams = LinearLayout.LayoutParams(context.dp(42), context.dp(42))
            scaleType = ImageView.ScaleType.FIT_CENTER
            clipToOutline = true
            background = makeGlassSurface(
                Color.TRANSPARENT,
                Color.TRANSPARENT,
                0,
                0,
                context.dp(10).toFloat()
            )
        }
        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = context.dp(11)
            }
        }
        val titleView = TextView(context).apply {
            textSize = 14f
            typeface = FerroType.DISPLAY
            setTextColor(FerroPalette.TEXT)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val subView = TextView(context).apply {
            textSize = 11.5f
            typeface = FerroType.BODY
            setTextColor(FerroPalette.MUTED)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titleCol.addView(titleView)
        titleCol.addView(subView)
        header.addView(iconView)
        header.addView(titleCol)

        val summaryView = TextView(context).apply {
            textSize = 11.5f
            typeface = FerroType.BODY
            setTextColor(FerroPalette.TEXT_SUB)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            ).apply {
                topMargin = context.dp(8)
            }
        }

        val footer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = context.dp(6)
            }
        }
        val actionPill = TextView(context).apply {
            text = "Install"
            textSize = 11f
            typeface = FerroType.LABEL
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(context.dp(14), context.dp(4), context.dp(14), context.dp(4))
            background = makeGlassSurface(
                FerroPalette.ACCENT,
                FerroPalette.ACCENT,
                0,
                0,
                context.dp(999).toFloat()
            )
        }
        val spacer = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }
        val compatBadge = TextView(context).apply {
            textSize = 9.5f
            typeface = FerroType.LABEL
            setTextColor(FerroPalette.GREEN)
            maxLines = 1
            gravity = Gravity.CENTER
            setPadding(context.dp(6), context.dp(2), context.dp(6), context.dp(2))
            val bg = Color.argb(34, 63, 185, 80)
            val stroke = Color.argb(125, 63, 185, 80)
            background = makeGlassSurface(bg, bg, stroke, context.dp(1), context.dp(6).toFloat())
        }
        val sizeView = TextView(context).apply {
            textSize = 10.5f
            typeface = FerroType.BODY
            setTextColor(FerroPalette.MUTED)
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = context.dp(6)
            }
        }
        footer.addView(actionPill)
        footer.addView(spacer)
        footer.addView(compatBadge)
        footer.addView(sizeView)

        card.addView(header)
        card.addView(summaryView)
        card.addView(footer)

        card.attachTvFocusAnimation(1.015f) { focused ->
            actionPill.visibility = if (focused || actionPill.tag == "SHOW_ALWAYS") View.VISIBLE else View.INVISIBLE
        }
        actionPill.visibility = View.INVISIBLE

        return Holder(card, iconView, titleView, subView, summaryView, actionPill, compatBadge, sizeView)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val app = items[position]
        val inst = installedResolver?.invoke(app) ?: installedMap[app.packageName]
        val hasUpdate = updateChecker?.invoke(app, inst) ?: (inst != null && app.versionCode > inst.versionCode)

        holder.titleView.text = app.name
        holder.subView.text = "${app.source.label} v${app.versionName}"
        holder.summaryView.text = app.summary.replace(Regex("<[^>]+>"), " ").replace(Regex("\\s+"), " ").trim()
        val isPhoneApp = app.compatTier == TvCompatTier.TOUCH_MOUSE
        holder.compatBadge.text = if (isPhoneApp) "Tablet/Phone" else "TV"
        val sizeStr = formatBytes(app.sizeBytes)
        holder.sizeView.text = sizeStr
        holder.sizeView.visibility = if (sizeStr.isNotEmpty()) View.VISIBLE else View.GONE

        when {
            hasUpdate -> {
                holder.actionPill.text = "Update"
                holder.actionPill.tag = "SHOW_ALWAYS"
                holder.actionPill.visibility = View.VISIBLE
                holder.actionPill.setTextColor(Color.WHITE)
                holder.actionPill.background = makeGlassSurface(FerroPalette.ACCENT, FerroPalette.ACCENT, 0, 0, context.dp(999).toFloat())
            }
            inst != null -> {
                holder.actionPill.text = "Installed"
                holder.actionPill.tag = "SHOW_ALWAYS"
                holder.actionPill.visibility = View.VISIBLE
                holder.actionPill.setTextColor(FerroPalette.GREEN)
                val bg = Color.argb(38, 63, 185, 80)
                val stroke = Color.argb(90, 63, 185, 80)
                holder.actionPill.background = makeGlassSurface(bg, bg, stroke, context.dp(1), context.dp(999).toFloat())
            }
            else -> {
                holder.actionPill.text = "Install"
                holder.actionPill.tag = null
                holder.actionPill.visibility = if (holder.itemView.isFocused) View.VISIBLE else View.INVISIBLE
                holder.actionPill.setTextColor(Color.WHITE)
                holder.actionPill.background = makeGlassSurface(FerroPalette.ACCENT, FerroPalette.ACCENT, 0, 0, context.dp(999).toFloat())
            }
        }

        iconLoader.load(app.iconUrl, app.name, app.packageName, app.repoName, holder.iconView)
        holder.actionPill.setOnClickListener {
            if (onQuickInstall != null && (inst == null || hasUpdate)) {
                onQuickInstall.invoke(app)
            } else {
                onSelect(app)
            }
        }
        holder.itemView.setOnClickListener { onSelect(app) }
    }

    class Holder(
        root: View,
        val iconView: ImageView,
        val titleView: TextView,
        val subView: TextView,
        val summaryView: TextView,
        val actionPill: TextView,
        val compatBadge: TextView,
        val sizeView: TextView
    ) : RecyclerView.ViewHolder(root)
}
