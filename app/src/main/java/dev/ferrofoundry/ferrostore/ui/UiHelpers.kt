package dev.ferrofoundry.ferrostore.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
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
import androidx.recyclerview.widget.RecyclerView
import dev.ferrofoundry.ferrostore.model.InstalledAppInfo
import dev.ferrofoundry.ferrostore.model.StoreApp
import dev.ferrofoundry.ferrostore.model.TvCompatTier
import java.util.Locale

object FerroPalette {
    const val BG = 0xFF0B0E14.toInt()
    const val RAIL = 0xFF111620.toInt()
    const val SURFACE = 0xFF171D29.toInt()
    const val SURFACE_FOCUS = 0xFF212A3B.toInt()
    const val ACCENT = 0xFFFF6B35.toInt()
    const val GREEN = 0xFF2EA043.toInt()
    const val BLUE = 0xFF388BFD.toInt()
    const val AMBER = 0xFFD29922.toInt()
    const val RED = 0xFFDA3633.toInt()
    const val TEXT = 0xFFF0F6FC.toInt()
    const val MUTED = 0xFF8B949E.toInt()
    const val BORDER = 0xFF263042.toInt()
}

private val FOCUS_INTERPOLATOR = DecelerateInterpolator(1.6f)

fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

fun makeRoundedBg(fillColor: Int, strokeColor: Int, strokePx: Int, radiusPx: Float): GradientDrawable {
    return GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = radiusPx
        setColor(fillColor)
        if (strokePx > 0) setStroke(strokePx, strokeColor)
    }
}

fun makeFocusStateDrawable(
    context: Context,
    idleFill: Int = FerroPalette.SURFACE,
    focusFill: Int = FerroPalette.SURFACE_FOCUS,
    idleBorder: Int = FerroPalette.BORDER,
    focusBorder: Int = FerroPalette.ACCENT,
    radiusDp: Int = 10
): StateListDrawable {
    val rad = context.dp(radiusDp).toFloat()
    val focused = makeRoundedBg(focusFill, focusBorder, context.dp(2), rad)
    val idle = makeRoundedBg(idleFill, idleBorder, context.dp(1), rad)
    return StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), focused)
        addState(intArrayOf(android.R.attr.state_pressed), focused)
        addState(intArrayOf(), idle)
    }
}

/**
 * Hardware-accelerated RenderThread focus animation: promotes to a GPU layer ONLY
 * during the 110 ms transition and releases it immediately for 0% idle GPU draw.
 */
fun View.attachTvFocusAnimation(scaleUp: Float = 1.035f, onFocusExtra: ((Boolean) -> Unit)? = null) {
    isFocusable = true
    isClickable = true
    setOnFocusChangeListener { v, hasFocus ->
        val scale = if (hasFocus) scaleUp else 1.0f
        v.animate().cancel()
        v.animate()
            .scaleX(scale)
            .scaleY(scale)
            .translationZ(if (hasFocus) 10f else 0f)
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
    val idleFill = if (primary) FerroPalette.ACCENT else FerroPalette.SURFACE
    val focusFill = if (primary) 0xFFFF8357.toInt() else FerroPalette.ACCENT
    val idleText = if (primary) Color.BLACK else FerroPalette.TEXT

    return TextView(context).apply {
        text = label
        textSize = 13f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(idleText)
        gravity = Gravity.CENTER
        setPadding(context.dp(16), context.dp(9), context.dp(16), context.dp(9))
        background = makeFocusStateDrawable(
            context = context,
            idleFill = idleFill,
            focusFill = focusFill,
            idleBorder = if (primary) FerroPalette.ACCENT else FerroPalette.BORDER,
            focusBorder = FerroPalette.TEXT,
            radiusDp = 8
        )
        attachTvFocusAnimation(1.04f) { focused ->
            setTextColor(if (focused || primary) Color.BLACK else FerroPalette.TEXT)
        }
        setOnClickListener { onClick() }
    }
}

fun makeTvEditText(context: Context, hintText: String, initial: String = ""): EditText {
    return EditText(context).apply {
        setText(initial)
        hint = hintText
        setTextColor(FerroPalette.TEXT)
        setHintTextColor(FerroPalette.MUTED)
        textSize = 13f
        isSingleLine = true
        imeOptions = EditorInfo.IME_ACTION_DONE
        setPadding(context.dp(12), context.dp(9), context.dp(12), context.dp(9))
        background = makeFocusStateDrawable(
            context = context,
            idleFill = FerroPalette.SURFACE,
            focusFill = FerroPalette.SURFACE_FOCUS,
            idleBorder = FerroPalette.BORDER,
            focusBorder = FerroPalette.ACCENT,
            radiusDp = 8
        )
    }
}

fun makeBadgeView(context: Context, label: String, color: Int): TextView {
    return TextView(context).apply {
        text = label
        textSize = 10f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(color)
        setPadding(context.dp(7), context.dp(2), context.dp(7), context.dp(2))
        val bgColor = Color.argb(46, Color.red(color), Color.green(color), Color.blue(color))
        background = makeRoundedBg(bgColor, 0, 0, context.dp(5).toFloat())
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
            layoutParams = RecyclerView.LayoutParams(context.dp(232), context.dp(140)).apply {
                setMargins(context.dp(6), context.dp(6), context.dp(6), context.dp(6))
            }
            setPadding(context.dp(13), context.dp(12), context.dp(13), context.dp(12))
            background = makeFocusStateDrawable(context, radiusDp = 12)
            attachTvFocusAnimation(1.04f)
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val iconView = ImageView(context).apply {
            layoutParams = LinearLayout.LayoutParams(context.dp(40), context.dp(40))
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = makeRoundedBg(FerroPalette.RAIL, 0, 0, context.dp(8).toFloat())
        }
        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = context.dp(10)
            }
        }
        val titleView = TextView(context).apply {
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(FerroPalette.TEXT)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val subView = TextView(context).apply {
            textSize = 11f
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
            setTextColor(FerroPalette.MUTED)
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
            typeface = Typeface.DEFAULT_BOLD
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
        holder.compatView.background = makeRoundedBg(
            Color.argb(46, Color.red(c), Color.green(c), Color.blue(c)),
            0,
            0,
            context.dp(5).toFloat()
        )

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
