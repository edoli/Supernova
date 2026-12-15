package com.supernova.launcher.widget

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.text.format.DateFormat
import android.view.View
import android.view.ViewTreeObserver
import androidx.core.content.ContextCompat
import androidx.core.graphics.createBitmap
import com.supernova.launcher.R
import com.supernova.launcher.data.ClockSpec
import com.supernova.launcher.data.LauncherPrefs
import com.supernova.launcher.ui.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

@Suppress("MagicNumber") // Initial grid spans, weights and ARGB swatches.
enum class ClockPreset(val title: Int, val cols: Int, val rows: Int, val spec: ClockSpec) {
    DIGITAL(R.string.clock_digital, 3, 2, ClockSpec()),
    STACKED(R.string.clock_stacked, 2, 2, ClockSpec(
        face = ClockSpec.Face.STACKED, date = false, weight = 750,
        background = 0xFF241D31.toInt(), accent = 0xFFFFB6CB.toInt()
    )),
    ANALOG(R.string.clock_analog, 2, 2, ClockSpec(
        face = ClockSpec.Face.ANALOG, date = false, seconds = true,
        foreground = 0xFF173B37.toInt(), accent = 0xFF008B72.toInt(),
        background = 0xFFE1F5E9.toInt(), radius = 120
    ));

    fun spans(prefs: LauncherPrefs) = minOf(cols, prefs.gridCols) to minOf(rows, prefs.gridRows)
}

// The picker, editor and workspace use the same drawing and sizing rules.
@Suppress("MagicNumber") // Geometry is expressed as fractions of the measured face and dial radius.
internal class ClockView(context: Context, initial: ClockSpec, private val widgetRadiusDp: Int?) : View(context) {
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val visible = Rect()
    private var now = ZonedDateTime.now(initial.zoneId())
    private var time = ""
    private var date = ""
    private var active = false
    private var fontJob: Job? = null
    private var customTypeface: Typeface? = initial.customFont?.let(ClockFonts::cached)
    var radiusScale = 1f
    private val tick = Runnable { refresh() }
    // Pager children can move on screen without a visibility or size change.
    private val visibilityCheck = ViewTreeObserver.OnPreDrawListener {
        updateVisibility()
        true
    }
    private val changes = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = refresh()
    }

    var spec = initial
        set(value) {
            val changed = field.customFont != value.customFont
            field = value
            if (changed) {
                customTypeface = value.customFont?.let(ClockFonts::cached)
                if (isAttachedToWindow) loadFont()
            }
            refresh()
        }

    init {
        refresh()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        loadFont()
        viewTreeObserver.addOnPreDrawListener(visibilityCheck)
    }

    override fun onDetachedFromWindow() {
        fontJob?.cancel()
        viewTreeObserver.removeOnPreDrawListener(visibilityCheck)
        setActive(false)
        super.onDetachedFromWindow()
    }

    private fun loadFont() {
        fontJob?.cancel()
        val key = spec.customFont ?: return
        if (customTypeface != null) return
        fontJob = CoroutineScope(Dispatchers.Main.immediate).launch {
            customTypeface = withContext(Dispatchers.IO) { ClockFonts.load(context, key) }
            refresh()
        }
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible) updateVisibility() else setActive(false)
    }

    private fun updateVisibility() {
        setActive(isAttachedToWindow && isShown && windowVisibility == VISIBLE && getGlobalVisibleRect(visible))
    }

    private fun setActive(value: Boolean) {
        if (active == value) return
        active = value
        if (value) {
            val filter = IntentFilter(Intent.ACTION_TIME_CHANGED).apply {
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
                addAction(Intent.ACTION_DATE_CHANGED)
            }
            ContextCompat.registerReceiver(context, changes, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            refresh()
        } else {
            removeCallbacks(tick)
            context.unregisterReceiver(changes)
        }
    }

    private fun refresh() {
        val locale = resources.configuration.locales[0]
        now = ZonedDateTime.now(spec.zoneId())
        time = spec.timeText(now, DateFormat.is24HourFormat(context), locale)
        date = if (spec.showDate) {
            val pattern = DateFormat.getBestDateTimePattern(locale, "MMMEd")
            DateTimeFormatter.ofPattern(pattern, locale).format(now)
        } else ""
        contentDescription = listOf(time, date, spec.zone).filter { it.isNotEmpty() }.joinToString(", ")
        val family = when (spec.font) {
            ClockSpec.Font.SANS -> "sans-serif"
            ClockSpec.Font.CONDENSED -> "sans-serif-condensed"
            ClockSpec.Font.SERIF -> "serif"
            ClockSpec.Font.MONO -> "monospace"
        }
        val base = customTypeface ?: Typeface.create(family, Typeface.NORMAL)
        ink.typeface = Typeface.create(base, spec.weight.coerceIn(100, 900), false)
        invalidate()
        if (active) {
            removeCallbacks(tick)
            postDelayed(tick, spec.delayMillis(System.currentTimeMillis()))
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w < 1 || h < 1) return
        val radius = dp(WidgetCorners.clockDp(spec, widgetRadiusDp).toFloat()) * radiusScale
        ink.color = spec.background
        canvas.drawRoundRect(0f, 0f, w, h, radius, radius, ink)
        val scale = spec.scale.coerceIn(40, 100) / 100f
        val inset = minOf(w, h) * .085f
        val areaW = (w - inset * 2) * scale
        val areaH = (h - inset * 2) * scale
        canvas.save()
        canvas.translate(inset + aligned(w - 2 * inset - areaW), (h - areaH) / 2)
        if (!spec.showTime) {
            digits(canvas, areaW, areaH, date, "")
            canvas.restore()
            return
        }
        // Keep the date close to the digits even on tall cells or with seconds enabled.
        val contentHeight = if (spec.face == ClockSpec.Face.DIGITAL && date.isNotEmpty()) {
            ink.textSize = 100f
            val fittedLine = areaW * (ink.descent() - ink.ascent()) / ink.measureText(time).coerceAtLeast(1f)
            minOf(areaH, fittedLine * 1.6f)
        } else areaH
        canvas.translate(0f, (areaH - contentHeight) / 2)
        val dateHeight = if (date.isEmpty()) 0f else minOf(contentHeight * .26f, areaW * .14f)
        val body = contentHeight - dateHeight
        when (spec.face) {
            ClockSpec.Face.ANALOG -> dial(canvas, areaW, body)
            ClockSpec.Face.DIGITAL -> digits(canvas, areaW, body, time.substringBefore(':'), time.substring(2))
            ClockSpec.Face.STACKED -> {
                val suffix = time.substring(5).trimStart(':', ' ')
                val line = body / if (suffix.isEmpty()) 2f else 2.48f
                digits(canvas, areaW, line, time.take(2), "")
                canvas.translate(0f, line)
                digits(canvas, areaW, line, "", time.substring(3, 5))
                if (suffix.isNotEmpty()) {
                    canvas.translate(0f, line)
                    digits(canvas, areaW, line * .48f, suffix, "")
                }
                canvas.translate(0f, if (suffix.isEmpty()) -line else -2 * line)
            }
        }
        if (dateHeight > 0) {
            canvas.translate(0f, body)
            digits(canvas, areaW, dateHeight, date, "")
        }
        canvas.restore()
    }

    private fun digits(canvas: Canvas, w: Float, h: Float, first: String, second: String) {
        ink.textSize = 100f
        val width = ink.measureText(first) + ink.measureText(second)
        val height = ink.descent() - ink.ascent()
        ink.textSize = 100f * minOf(w / width.coerceAtLeast(1f), h / height)
        val left = aligned(w - ink.measureText(first) - ink.measureText(second))
        val baseline = (h - ink.ascent() - ink.descent()) / 2
        ink.color = spec.foreground
        canvas.drawText(first, left, baseline, ink)
        ink.color = spec.accent
        canvas.drawText(second, left + ink.measureText(first), baseline, ink)
    }

    private fun dial(canvas: Canvas, w: Float, h: Float) {
        val r = minOf(w, h) * .49f
        canvas.save()
        canvas.translate(aligned(w - 2 * r) + r, h / 2)
        ink.color = spec.foreground
        repeat(60) { i ->
            val major = i % 5 == 0
            ink.strokeWidth = r * if (major) .039f else .012f
            canvas.drawLine(0f, -r, 0f, -r * if (major) .87f else .965f, ink)
            canvas.rotate(6f)
        }
        fun hand(angle: Float, length: Float, thickness: Float, tail: Float = 0f) {
            canvas.save()
            canvas.rotate(angle)
            ink.strokeWidth = thickness * r
            canvas.drawLine(0f, tail * r, 0f, -length * r, ink)
            canvas.restore()
        }
        hand(now.hour * 30f + now.minute / 2f, .49f, .084f)
        hand(now.minute * 6f, .74f, .058f)
        ink.color = spec.accent
        if (spec.seconds) hand(now.second * 6f, .83f, .022f, .2f)
        canvas.drawCircle(0f, 0f, .067f * r, ink)
        canvas.restore()
    }

    companion object {
        fun preview(context: Context, preset: ClockPreset, width: Int, height: Int, widgetRadiusDp: Int?): Bitmap {
            val view = ClockView(context, preset.spec, widgetRadiusDp)
            view.layout(0, 0, width, height)
            return createBitmap(width, height).also { view.draw(Canvas(it)) }
        }
    }
}

private fun ClockView.aligned(space: Float) = when (spec.alignment) {
    ClockSpec.Alignment.LEFT -> 0f
    ClockSpec.Alignment.CENTER -> space / 2
    ClockSpec.Alignment.RIGHT -> space
}
