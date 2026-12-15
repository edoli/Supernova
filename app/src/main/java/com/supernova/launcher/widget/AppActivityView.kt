package com.supernova.launcher.widget

import android.content.Context
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.supernova.launcher.R
import com.supernova.launcher.data.AppCatalog
import com.supernova.launcher.data.LaunchableApp
import com.supernova.launcher.databinding.WidgetAppActivityBinding
import com.supernova.launcher.databinding.WidgetAppActivityRowBinding
import com.supernova.launcher.databinding.WidgetAppActivityTileBinding
import com.supernova.launcher.runLogged
import com.supernova.launcher.ui.PressScale
import com.supernova.launcher.ui.SearchAppTab
import com.supernova.launcher.ui.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Home and feed use the same native tiles. A ranking update rebinds existing
// slots, and a resize only rebuilds the grid when its dimensions change.
internal class AppActivityView(
    context: Context,
    val spec: AppActivitySpec,
    private val updates: Flow<ActivityContent>,
    private val catalog: AppCatalog,
    private val open: (LaunchableApp, View) -> Unit
) : FrameLayout(context), WidgetCardShape {
    private val inflater = LayoutInflater.from(context)
    private val binding = WidgetAppActivityBinding.inflate(inflater, this, true)
    private val style = spec.appearance.clamped()
    private val plate = binding.root.background.mutate() as GradientDrawable
    private val textColor = when {
        style.background == null -> context.getColor(R.color.textPrimary)
        Color.alpha(style.background) < OPAQUE_ENOUGH -> context.getColor(R.color.onWallpaper)
        else -> PressScale.contrast(style.background)
    }
    private val tiles = ArrayList<Tile>()
    private var content: ActivityContent? = null
    private var gridWidth = -1
    private var gridHeight = -1
    private var grid: AppActivityGrid? = null
    private var observation: Job? = null
    private var activeScope: CoroutineScope? = null

    override var cornerRadiusPx: Float? = null
        set(value) {
            if (field == value) return
            field = value
            updateShape()
        }
    override var squareCorners = false
        set(value) {
            if (field == value) return
            field = value
            updateShape()
        }
    override var cardInset = SupernovaWidgetHostView.CardInset()
        set(value) {
            if (field == value) return
            field = value
            invalidateOutline()
        }

    init {
        isSaveFromParentEnabled = false
        binding.widgetActivityTitle.apply {
            setText(spec.title)
            setTextColor(textColor)
            isVisible = style.showTitle
        }
        binding.widgetActivityEmpty.apply {
            val newApps = spec.tab == SearchAppTab.NEW_UPDATED
            setText(if (newApps) R.string.widget_no_new_apps else R.string.widget_no_used_apps)
            if (style.background != null) setTextColor(textColor)
        }
        style.background?.let { plate.setColor(it) }
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val inset = cardInset
                val x = inset.x.toInt()
                val y = inset.y.toInt()
                val radius = if (inset.inUse) inset.radius else plate.cornerRadius
                outline.setRoundRect(x, y, width - x, height - y, radius)
            }
        }
        clipToOutline = true
        updateShape()
    }

    private fun updateShape() {
        plate.cornerRadius = if (squareCorners) 0f else
            cornerRadiusPx ?: resources.getDimension(R.dimen.app_activity_widget_radius)
        invalidateOutline()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        val owner = findViewTreeLifecycleOwner() ?: return
        observation = owner.lifecycleScope.launch {
            owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                activeScope = this
                updates.collect {
                    content = it
                    bindTiles()
                }
            }
        }
    }

    override fun onDetachedFromWindow() {
        observation?.cancel()
        observation = null
        activeScope = null
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        if (gridWidth != width || gridHeight != height) {
            gridWidth = width
            gridHeight = height
            updateGrid(width, height)
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun updateGrid(width: Int, height: Int) {
        val metrics = resources.displayMetrics
        val label = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, style.labelSp.toFloat(), metrics)
        val next = AppActivityGrid.fit(
            width / metrics.density, height / metrics.density,
            style, label / metrics.density
        )
        if (grid != next) {
            grid = next
            val x = context.dp(next.padding.horizontal)
            val y = context.dp(next.padding.vertical)
            binding.root.setPadding(x, y, x, y)
            tiles.forEach { it.cancelLoad() }
            binding.widgetActivityRows.removeAllViews()
            tiles.clear()
            bindTiles()
        }
    }

    private fun bindTiles() {
        val layout = grid ?: return
        val current = content ?: return
        val count = minOf(current.apps.size, layout.capacity)
        val container = binding.widgetActivityRows
        binding.widgetActivityEmpty.isVisible = count == 0
        while (tiles.size > count) {
            val tile = tiles.removeAt(tiles.lastIndex)
            tile.cancelLoad()
            val row = tile.view.parent as LinearLayout
            row.removeView(tile.view)
            if (row.childCount == 0) container.removeView(row)
        }
        for (index in 0 until count) {
            if (index == tiles.size) {
                if (index % layout.columns == 0) {
                    val row = WidgetAppActivityRowBinding.inflate(inflater, container, true).root
                    row.weightSum = layout.columns.toFloat()
                    row.layoutParams.height = context.dp(layout.rowDp)
                }
                tiles.add(Tile(container.getChildAt(index / layout.columns) as LinearLayout, layout))
            }
            tiles[index].bind(current.apps[index], current.generation)
        }
    }

    private inner class Tile(row: LinearLayout, layout: AppActivityGrid) {
        private val binding = WidgetAppActivityTileBinding.inflate(inflater, row, true)
        val view = binding.root
        private var app: LaunchableApp? = null
        private var generation = -1
        private var loading: Job? = null

        init {
            val size = context.dp(layout.iconDp)
            binding.widgetActivityIcon.layoutParams.apply { width = size; height = size }
            binding.widgetActivityLabel.apply {
                textSize = style.labelSp.toFloat()
                setTextColor(textColor)
            }
            PressScale.attachIcon(view)
            view.setOnClickListener { app?.let { selected -> open(selected, binding.widgetActivityIcon) } }
            view.setOnLongClickListener { this@AppActivityView.performLongClick() }
        }

        fun cancelLoad() {
            loading?.cancel()
            loading = null
        }

        fun bind(next: LaunchableApp, version: Int) {
            val icon = binding.widgetActivityIcon
            val ready = icon.drawable != null || loading?.isActive == true
            if (app == next && generation == version && ready) return
            cancelLoad()
            app = next
            generation = version
            view.contentDescription = next.label
            binding.widgetActivityLabel.text = next.label
            binding.widgetActivityLabel.isVisible = !next.hideLabel
            val cached = catalog.cachedIcon(next)
            icon.setImageDrawable(cached?.constantState?.newDrawable(resources) ?: cached)
            if (cached == null) {
                loading = activeScope?.launch {
                    val drawable = withContext(Dispatchers.Default) {
                        runLogged("load activity widget icon") { catalog.iconFor(next) }.getOrNull()
                            ?: context.packageManager.defaultActivityIcon
                    }
                    icon.setImageDrawable(drawable.constantState?.newDrawable(resources) ?: drawable)
                }
            }
        }
    }

    private companion object {
        const val OPAQUE_ENOUGH = 128
    }
}
