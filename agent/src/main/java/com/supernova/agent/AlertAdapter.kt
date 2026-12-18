package com.supernova.agent

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import com.supernova.shared.search.SearchableApp

internal data class AlertApp(
    val pkg: String,
    override val label: String,
    val icon: Drawable.ConstantState? = null,
    val activity: String? = null,
    override val englishTitle: String? = null,
    override val koreanModelNames: List<String> = emptyList()
) : SearchableApp {
    override val packageName get() = pkg
}

internal fun PackageManager.alertApp(pkg: String): AlertApp = try {
    val info = if (Build.VERSION.SDK_INT >= 33) getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0))
        else getApplicationInfo(pkg, 0)
    AlertApp(pkg, getApplicationLabel(info).toString(), getApplicationIcon(info).constantState)
} catch (_: PackageManager.NameNotFoundException) {
    AlertApp(pkg, pkg, defaultActivityIcon.constantState)
}

internal data class AlertRow(val alert: SavedAlert, val app: AlertApp, val day: String?, val clock: String)

internal class AlertAdapter(
    val selected: Map<Long, AlertRow>,
    private val click: (AlertRow) -> Unit,
    private val select: (AlertRow) -> Unit
) : RecyclerView.Adapter<AlertAdapter.Holder>() {
    private val entries = mutableListOf<AlertRow>()
    val last get() = entries.lastOrNull()?.alert
    var selecting = false
        set(value) {
            field = value
            notifyItemRangeChanged(0, itemCount, SELECTION)
        }

    fun append(items: List<AlertRow>) {
        val start = itemCount
        entries.addAll(items)
        notifyItemRangeInserted(start, items.size)
    }

    fun clear() {
        val count = itemCount
        entries.clear()
        notifyItemRangeRemoved(0, count)
    }

    override fun getItemCount() = entries.size
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(parent.context)

    override fun onBindViewHolder(holder: Holder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isEmpty()) onBindViewHolder(holder, position)
        else holder.selection(entries[position])
    }

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(entries[position])

    inner class Holder(ctx: Context) : RecyclerView.ViewHolder(ctx.stack()) {
        private val date = ctx.caption(14, true, R.color.ch_faint)
        private val card = ctx.stack(false)
        private val icon = ImageView(ctx)
        private val name = ctx.caption(13, true, R.color.ch_accent)
        private val time = ctx.caption(12, color = R.color.ch_faint)
        private val badge = ctx.caption(11, true, R.color.ch_faint)
        private val title = ctx.caption(16, true)
        private val body = ctx.caption(15)
        private val check = CheckBox(ctx)

        init {
            with(ctx) {
                val root = itemView as LinearLayout
                root.layoutParams = RecyclerView.LayoutParams(-1, -2)
                root.place(date, top = 14, start = 6, bottom = 9)
                root.place(card, bottom = 8)
                card.gravity = Gravity.TOP
                card.setPadding(px(14), px(13), px(14), px(14))
                card.place(icon, 35, 35, top = 1, end = 12)
                val text = stack()
                card.place(text, 0, -2, 1f)
                check.isClickable = false
                check.isFocusable = false
                check.importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
                card.place(check, 32, 36, start = 6)
                val top = stack(false)
                text.place(top)
                name.oneLine()
                top.place(name, 0, -2, 1f)
                badge.setText(R.string.timeline_removed)
                badge.setPadding(px(7), px(2), px(7), px(2))
                badge.background = rounded(R.color.ch_bg, 8)
                top.place(badge, -2, -2, start = 5)
                top.place(time, -2, -2, start = 8)
                title.maxLines = 2
                title.ellipsize = TextUtils.TruncateAt.END
                text.place(title, top = 5)
                body.maxLines = 3
                body.ellipsize = TextUtils.TruncateAt.END
                text.place(body, top = 3)
            }
        }

        fun selection(row: AlertRow) {
            val active = selected.containsKey(row.alert.id)
            check.isVisible = selecting
            check.isChecked = active
            card.isSelected = active
            card.background = card.context.press(18, if (active) R.color.ch_chip else R.color.ch_card)
        }

        fun bind(row: AlertRow) {
            date.isVisible = row.day != null
            date.text = row.day
            icon.setImageDrawable(row.app.icon?.newDrawable(icon.resources))
            if (icon.drawable == null) icon.setImageDrawable(icon.context.packageManager.defaultActivityIcon)
            name.text = row.app.label
            time.text = row.clock
            badge.isVisible = row.alert.removed != null
            title.text = row.alert.heading
            title.isVisible = title.text.isNotBlank()
            body.text = row.alert.text
            body.isVisible = body.text.isNotBlank()
            card.setOnClickListener { click(row) }
            card.setOnLongClickListener { select(row); true }
            selection(row)
        }
    }

    private companion object { const val SELECTION = "selection" }
}
