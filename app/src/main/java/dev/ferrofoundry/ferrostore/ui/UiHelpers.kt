package dev.ferrofoundry.ferrostore.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import dev.ferrofoundry.ferrostore.model.InstalledAppInfo
import dev.ferrofoundry.ferrostore.model.StoreApp
import dev.ferrofoundry.ferrostore.model.TvCompatTier
import java.util.Locale

/**
 * Ferro-Foundry Liquid-Glass Palette & Geometric Typography
 */
object FerroPalette {
    const val BG = 0xFF090C12.toInt()
    const val RAIL = 0xEE0E131D.toInt()
    const val GLASS_CARD = 0xCC151C28.toInt()
    const val GLASS_CARD_FOCUS = 0xF21E283A.toInt()
    const val GLASS_PILL = 0xB3192130.toInt()
    const val GLASS_PILL_FOCUS = 0xFF232E42.toInt()
    const val GLASS_STROKE = 0x38FFFFFF.toInt()
    const val GLASS_STROKE_FOCUS = 0xFFFF6B35.toInt()
    const val ACCENT = 0xFFFF6B35.toInt()
    const val ACCENT_GLOW = 0xFFFF8559.toInt()
    const val GREEN = 0xFF3FB950.toInt()
    const val BLUE = 0xFF58A6FF.toInt()
    const val AMBER = 0xFFE3B341.toInt()
    const val TEXT = 0xFFF4F7FB.toInt()
    const val TEXT_SUB = 0xFFAAB4C4.toInt()
    const val MUTED = 0xFF7D8899.toInt()
}

object FerroType {
    val DISPLAY: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    val BODY: Typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    val LABEL: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    val MONO: Typeface = Typeface.MONOSPACE
}

private val FOCUS_INTERPOLATOR = DecelerateInterpolator(1.6f)

fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

/**
 * Computes exact card width so 3 full cards fit cleanly inside the right workspace
 * with zero horizontal clipping on the 3rd card.
 */
fun Context.computeThreeColumnCardWidth(): Int {
    val screenW = resources.displayMetrics.widthPixels
    val railW = dp(212)
    val workspaceHorizontalPad = dp(24) * 2
    val cardMargins = dp(6) * 6 // 3 cards * (start 6dp + end 6dp)
    val available = (screenW - railW - workspaceHorizontalPad - cardMargins).coerceAtLeast(dp(540))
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
    idleTop: Int = 0xCC18202E.toInt(),
    idleBottom: Int = 0xCC111722.toInt(),
    focusTop: Int = 0xF5243044.toInt(),
    focusBottom: Int = 0xF5192232.toInt(),
    idleBorder: Int = FerroPalette.GLASS_STROKE,
    focusBorder: Int = FerroPalette.GLASS_STROKE_FOCUS,
    radiusDp: Int = 18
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

/**
 * Hardware-accelerated RenderThread focus transition: promotes to a GPU layer ONLY
 * during the 110 ms transition and releases it immediately for 0% idle GPU draw.
 */
fun View.attachTvFocusAnimation(scaleUp: Float = 1.03f, onFocusExtra: ((Boolean) -> Unit)? = null) {
    isFocusable = true
    isClickable = true
    setOnFocusChangeListener { v, hasFocus ->
        val scale = if (hasFocus) scaleUp else 1.0f
        v.animate().cancel()
        v.animate()
            .scaleX(scale)
            .scaleY(scale)
            .translationZ(if (hasFocus) 12f else 0f)
            .setDuration(110L)
            .setInterpolator(FOCUS_INTERPOLATOR)
            .withLayer()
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
    val idleTop = if (primary) FerroPalette.ACCENT else 0xCC1B2434.toInt()
    val idleBottom = if (primary) 0xFFE55A28.toInt() else 0xCC131926.toInt()
    val focusTop = if (primary) FerroPalette.ACCENT_GLOW else FerroPalette.ACCENT
    val focusBottom = if (primary) FerroPalette.ACCENT else 0xFFE55A28.toInt()
    val idleText = if (primary) 0xFF0A0D12.toInt() else FerroPalette.TEXT

    return TextView(context).apply {
        text = label
        textSize = 12.5f
        typeface = FerroType.LABEL
        letterSpacing = 0.02f
        setTextColor(idleText)
        gravity = Gravity.CENTER
        // Full rounded-pill stadium corners (999dp)
        setPadding(context.dp(18), context.dp(9), context.dp(18), context.dp(9))
        background = makeLiquidGlassDrawable(
            context = context,
            idleTop = idleTop,
            idleBottom = idleBottom,
            focusTop = focusTop,
            focusBottom = focusBottom,
            idleBorder = if (primary) 0x66FFFFFF else FerroPalette.GLASS_STROKE,
            focusBorder = 0xCCFFFFFF.toInt(),
            radiusDp = 999
        )
        attachTvFocusAnimation(1.04f) { focused ->
            setTextColor(if (focused || primary) 0xFF0A0D12.toInt() else FerroPalette.TEXT)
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
            idleTop = 0xCC141B27.toInt(),
            idleBottom = 0xCC0F141E.toInt(),
            focusTop = 0xF21D2738.toInt(),
            focusBottom = 0xF2151D2B.toInt(),
            idleBorder = FerroPalette.GLASS_STROKE,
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
        letterSpacing = 0.03f
        setTextColor(color)
        setPadding(context.dp(9), context.dp(3), context.dp(9), context.dp(3))
        val topBg = Color.argb(48, Color.red(color), Color.green(color), Color.blue(color))
        val botBg = Color.argb(26, Color.red(color), Color.green(color), Color.blue(color))
        val stroke = Color.argb(90, Color.red(color), Color.green(color), Color.blue(color))
        background = makeGlassSurface(topBg, botBg, stroke, context.dp(1), context.dp(999).toFloat())
    }
}

fun compatColor(tier: TvCompatTier): Int = when (tier) {
    TvCompatTier.TV_NATIVE -> FerroPalette.GREEN
    TvCompatTier.TV_COMPATIBLE -> FerroPalette.BLUE
    TvCompatTier.TOUCH_MOUSE -> FerroPalette.AMBER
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
    private val onSelect: (StoreApp) -> Unit
) : RecyclerView.Adapter<AppCardAdapter.Holder>() {

    private var items: List<StoreApp> = emptyList()
    private var installedMap: Map<String, InstalledAppInfo> = emptyMap()

    fun submit(apps: List<StoreApp>, installed: Map<String, InstalledAppInfo>) {
        items = apps
        installedMap = installed
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = RecyclerView.LayoutParams(cardWidthPx, context.dp(146)).apply {
                setMargins(context.dp(6), context.dp(6), context.dp(6), context.dp(6))
            }
            setPadding(context.dp(14), context.dp(13), context.dp(14), context.dp(12))
            background = makeLiquidGlassDrawable(context, radiusDp = 18)
            attachTvFocusAnimation(1.03f)
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val iconView = ImageView(context).apply {
            layoutParams = LinearLayout.LayoutParams(context.dp(42), context.dp(42))
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
            background = makeGlassSurface(
                0xFF1D2636.toInt(),
                0xFF121824.toInt(),
                FerroPalette.GLASS_STROKE,
                context.dp(1),
                context.dp(12).toFloat()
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
            textSize = 11f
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
        }
        val compatView = makeBadgeView(context, "TV", FerroPalette.GREEN)
        val spacer = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }
        val rightView = TextView(context).apply {
            textSize = 10.5f
            typeface = FerroType.LABEL
            setTextColor(FerroPalette.MUTED)
        }
        footer.addView(compatView)
        footer.addView(spacer)
        footer.addView(rightView)

        card.addView(header)
        card.addView(summaryView)
        card.addView(footer)

        return Holder(card, iconView, titleView, subView, summaryView, compatView, rightView)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val app = items[position]
        val inst = installedMap[app.packageName]
        val hasUpdate = inst != null && app.versionCode > inst.versionCode

        holder.titleView.text = app.name
        holder.subView.text = "${app.source.label} • v${app.versionName}"
        holder.summaryView.text = app.summary

        val c = compatColor(app.compatTier)
        holder.compatView.text = app.compatTier.badge
        holder.compatView.setTextColor(c)
        val topBg = Color.argb(48, Color.red(c), Color.green(c), Color.blue(c))
        val botBg = Color.argb(26, Color.red(c), Color.green(c), Color.blue(c))
        val stroke = Color.argb(90, Color.red(c), Color.green(c), Color.blue(c))
        holder.compatView.background = makeGlassSurface(topBg, botBg, stroke, context.dp(1), context.dp(999).toFloat())

        when {
            hasUpdate -> {
                holder.rightView.text = "UPDATE"
                holder.rightView.setTextColor(FerroPalette.ACCENT)
            }
            inst != null -> {
                holder.rightView.text = "INSTALLED"
                holder.rightView.setTextColor(FerroPalette.GREEN)
            }
            else -> {
                holder.rightView.text = formatBytes(app.sizeBytes)
                holder.rightView.setTextColor(FerroPalette.MUTED)
            }
        }

        iconLoader.load(app.iconUrl, holder.iconView)
        holder.itemView.setOnClickListener { onSelect(app) }
    }

    class Holder(
        root: View,
        val iconView: ImageView,
        val titleView: TextView,
        val subView: TextView,
        val summaryView: TextView,
        val compatView: TextView,
        val rightView: TextView
    ) : RecyclerView.ViewHolder(root)
}
