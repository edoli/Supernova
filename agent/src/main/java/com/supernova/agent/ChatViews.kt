package com.supernova.agent

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.widget.TextViewCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.setPadding
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

internal fun Context.px(value: Int) = (resources.displayMetrics.density * value).roundToInt()
internal fun Context.rounded(@ColorRes color: Int, radius: Int, border: Boolean = false) =
    GradientDrawable().also {
        it.setColor(getColor(color))
        it.cornerRadius = px(radius).toFloat()
        if (border) it.setStroke(px(1).coerceAtLeast(1), getColor(R.color.ch_line))
    }

internal fun Context.press(radius: Int = 14, fill: Int? = null) = RippleDrawable(
    ColorStateList.valueOf(ColorUtils.setAlphaComponent(getColor(R.color.ch_accent), 36)),
    fill?.let { rounded(it, radius) }, rounded(R.color.ch_card, radius)
)

internal fun Context.stack(vertical: Boolean = true) = LinearLayout(this).apply {
    orientation = if (vertical) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
    if (!vertical) gravity = Gravity.CENTER_VERTICAL
}

internal fun LinearLayout.place(child: View, w: Int = -1, h: Int = -2, weight: Float = 0f,
    top: Int = 0, start: Int = 0, end: Int = 0, bottom: Int = 0) {
    fun size(n: Int) = if (n <= 0) n else context.px(n)
    addView(child, LinearLayout.LayoutParams(size(w), size(h), weight).apply {
        topMargin = context.px(top)
        bottomMargin = context.px(bottom)
        marginStart = context.px(start)
        marginEnd = context.px(end)
    })
}

internal fun Context.caption(size: Int, strong: Boolean = false, @ColorRes color: Int = R.color.ch_ink) =
    TextView(this).apply {
        textSize = size.toFloat()
        setTextColor(getColor(color))
        if (strong) typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, 600, false)
        setLineSpacing(px(3).toFloat(), 1f)
    }

internal fun TextView.oneLine() {
    maxLines = 1
    ellipsize = TextUtils.TruncateAt.END
}

internal fun Context.glyph(@DrawableRes icon: Int, @StringRes label: Int, size: Int = 12, tap: () -> Unit) =
    ImageButton(this).apply {
        background = press(32)
        setPadding(px(size))
        imageTintList = ColorStateList.valueOf(getColor(R.color.ch_ink))
        setImageResource(icon)
        contentDescription = getString(label)
        tooltipText = contentDescription
        scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
        setOnClickListener { tap() }
    }

internal fun Context.menuRow(@DrawableRes icon: Int, @StringRes label: Int, click: (() -> Unit)? = null) =
    caption(16, true).apply {
        gravity = Gravity.CENTER_VERTICAL
        minHeight = px(54)
        background = press()
        setText(label)
        setPadding(px(14), px(9), px(14), px(9))
        setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, 0, 0)
        compoundDrawablePadding = px(15)
        TextViewCompat.setCompoundDrawableTintList(this, ColorStateList.valueOf(getColor(R.color.ch_ink)))
        if (click != null) setOnClickListener { click() }
    }

internal class ChatSheet(private val host: Context) : BottomSheetDialog(host) {
    private val items = host.stack().apply { setPadding(host.px(12), host.px(15), host.px(12), host.px(24)) }
    init {
        window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        items.place(View(host).apply { background = host.rounded(R.color.ch_line, 6) }, 34, 4, bottom = 12)
        (items.getChildAt(0).layoutParams as LinearLayout.LayoutParams).gravity = Gravity.CENTER_HORIZONTAL
        setContentView(android.widget.ScrollView(host).apply { addView(items) })
    }
    fun item(icon: Int, label: Int, click: () -> Unit) {
        items.place(host.menuRow(icon, label) { dismiss(); click() })
    }
}

// Draw the Supernova mark from a family of folded rings. Reuse the paths across redraws.
internal class NovaMark(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val rings = List(58) { index ->
        val t = index / 57.0
        Path().apply {
            for (step in 0..180) {
                val a = step * PI / 90
                val r = 44 + 6 * cos(3 * a + t * PI * 2) + 5 * sin(2 * a - t * PI * 2)
                val x = (r * cos(a) + 7 * sin(t * PI * 2 + a)).toFloat()
                val y = (r * sin(a) + 7 * cos(t * PI * 2 - a)).toFloat()
                if (step == 0) moveTo(x, y) else lineTo(x, y)
            }
            close()
        }
    }
    private val ink = LinearGradient(-50f, -38f, 45f, 42f,
        intArrayOf(0xFF31B8EB.toInt(), 0xFF4861FA.toInt(), 0xFF8352EF.toInt(), 0xFFC174F1.toInt()),
        null, Shader.TileMode.CLAMP)
    private val star = AppCompatResources.getDrawable(context, R.drawable.ch_mark)!!.mutate().apply {
        setTint(context.getColor(R.color.ch_accent))
        setBounds(-17, -17, 17, 17)
    }
    override fun onDraw(canvas: Canvas) {
        val scale = minOf(width, height) / 124f
        canvas.translate(width / 2f, height / 2f)
        canvas.scale(scale, scale)
        paint.shader = ink
        paint.strokeWidth = 0.74f
        paint.alpha = 128
        rings.forEach { canvas.drawPath(it, paint) }
        star.draw(canvas)
    }
}
