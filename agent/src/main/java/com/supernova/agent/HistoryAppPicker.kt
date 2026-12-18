package com.supernova.agent

import android.content.Context
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.drawable.Drawable
import android.text.TextUtils
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.Checkable
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.RadioButton
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.core.widget.TextViewCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun Context.historySearchBar(search: EditText, @StringRes hintId: Int, changed: () -> Unit): LinearLayout {
    val clear = glyph(R.drawable.ch_close, R.string.timeline_clear) { search.text.clear() }
    val searchBar = stack(false).apply { background = rounded(R.color.ch_card, 16, true) }
    search.apply {
        background = null
        setSingleLine()
        setHint(hintId)
        textSize = 15f
        setPadding(px(14), 0, 0, 0)
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        isSaveEnabled = false
        imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ch_search, 0, 0, 0)
        compoundDrawablePadding = px(10)
        TextViewCompat.setCompoundDrawableTintList(this, ColorStateList.valueOf(getColor(R.color.ch_faint)))
        doAfterTextChanged {
            clear.isVisible = !it.isNullOrEmpty()
            changed()
        }
    }
    clear.isVisible = false
    searchBar.place(search, 0, 48, 1f)
    searchBar.place(clear, 48, 48)
    return searchBar
}

internal class HistoryAppPicker(private val host: Context, private var apps: List<AlertApp>) {
    private val selected = mutableSetOf<String>()
    private val panel = host.stack()
    private val search = EditText(host)
    private val list = ListView(host).apply { divider = null }
    private val indexing = ProgressBar(host, null, android.R.attr.progressBarStyleHorizontal).apply {
        isIndeterminate = true
    }
    private val empty = host.caption(15, color = R.color.ch_faint).apply {
        gravity = Gravity.CENTER
        setText(R.string.history_no_apps)
    }
    private val builder = MaterialAlertDialogBuilder(host).setTitle(R.string.history_apps)
        .setView(panel).setNegativeButton(android.R.string.cancel, null)
    private val icons = LruCache<String, Drawable.ConstantState>(48)
    private lateinit var dialog: AlertDialog
    private val adapter = AppAdapter()
    private var filtering: Job? = null

    init {
        panel.place(host.historySearchBar(search, R.string.history_find, ::filter), top = 12, start = 18, end = 18)
        panel.isFocusableInTouchMode = true
        panel.requestFocus()
    }

    fun chooseSource(source: AlertApp?, onPicked: (AlertApp?) -> Unit): AlertDialog {
        list.choiceMode = ListView.CHOICE_MODE_SINGLE
        source?.let { selected.add(it.pkg) }
        val all = RadioButton(host).apply {
            setText(R.string.timeline_apps)
            isChecked = apps.none { it.pkg in selected }
            setOnClickListener {
                dialog.dismiss()
                onPicked(null)
            }
        }
        panel.place(all, h = 48, start = 18, end = 18)
        list.setOnItemClickListener { _, _, position, _ ->
            dialog.dismiss()
            onPicked(adapter.getItem(position))
        }
        return show()
    }

    fun chooseTargets(rules: HistoryRules, onPicked: (HistoryRules) -> Unit): AlertDialog {
        list.choiceMode = ListView.CHOICE_MODE_MULTIPLE
        selected.addAll(rules.packages)
        val mode = MaterialSwitch(host).apply {
            isChecked = rules.onlySelected
            setText(if (isChecked) R.string.history_include else R.string.history_exclude)
            setOnCheckedChangeListener { _, checked ->
                setText(if (checked) R.string.history_include else R.string.history_exclude)
                selected.clear()
                list.clearChoices()
                adapter.notifyDataSetChanged()
            }
        }
        panel.place(mode, h = 52, start = 20, end = 20)
        list.setOnItemClickListener { _, _, position, _ ->
            val pkg = adapter.getItem(position).pkg
            if (list.isItemChecked(position)) selected.add(pkg) else selected.remove(pkg)
        }
        builder.setPositiveButton(android.R.string.ok) { _, _ ->
            onPicked(rules.copy(onlySelected = mode.isChecked, packages = selected.toSet()))
        }
        return show()
    }

    private fun show(): AlertDialog {
        panel.place(indexing, h = 3, start = 18, end = 18)
        panel.place(FrameLayout(host).apply {
            addView(list, -1, -1)
            addView(empty, -1, -1)
        }, h = 352, weight = 1f)
        dialog = builder.create()
        list.adapter = adapter
        filter()
        dialog.secureShow()
        dialog.lifecycleScope.launch {
            apps = withContext(Dispatchers.IO) { HistoryAppIndex.index(host, apps) }
            indexing.visibility = View.INVISIBLE
            if (search.text.isNotBlank()) filter()
            else empty.isVisible = apps.isEmpty()
        }
        return dialog
    }

    private fun filter() {
        filtering?.cancel()
        val query = search.text.toString()
        if (query.isBlank()) return display(apps)
        val snapshot = apps
        filtering = dialog.lifecycleScope.launch {
            val results = withContext(Dispatchers.Default) { historyAppMatches(snapshot, query) }
            display(results)
        }
    }

    private fun display(visible: List<AlertApp>) {
        if (visible == adapter.entries && visible.isNotEmpty()) return
        list.clearChoices()
        adapter.entries = visible
        adapter.notifyDataSetChanged()
        visible.forEachIndexed { index, app -> if (app.pkg in selected) list.setItemChecked(index, true) }
        list.setSelection(0)
        empty.isVisible = visible.isEmpty() && !indexing.isVisible
    }

    private inner class AppAdapter : BaseAdapter() {
        var entries: List<AlertApp> = emptyList()
        override fun getCount() = entries.size
        override fun getItem(position: Int) = entries[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
            (convertView as? AppRow ?: AppRow()).apply { bind(getItem(position)) }
    }

    private inner class AppRow : LinearLayout(host), Checkable {
        private val icon = ImageView(host)
        private val title = host.caption(16, strong = true)
        private val pkg = host.caption(12, color = R.color.ch_faint)
        private val choice = if (list.choiceMode == ListView.CHOICE_MODE_SINGLE) RadioButton(host) else CheckBox(host)
        private var loading: Job? = null

        init {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = host.px(68)
            setPaddingRelative(host.px(18), host.px(8), host.px(12), host.px(8))
            place(icon, 40, 40, end = 12)
            title.oneLine()
            pkg.maxLines = 2
            pkg.ellipsize = TextUtils.TruncateAt.END
            pkg.textDirection = TEXT_DIRECTION_LTR
            place(host.stack().apply {
                place(title)
                place(pkg, top = 1)
            }, 0, -2, 1f)
            choice.isClickable = false
            choice.isFocusable = false
            choice.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            place(choice, 36, 40, start = 6)
        }

        override fun isChecked() = choice.isChecked
        override fun setChecked(checked: Boolean) { choice.isChecked = checked }
        override fun toggle() = choice.toggle()

        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            info.isCheckable = true
            info.isChecked = choice.isChecked
        }

        fun bind(app: AlertApp) {
            title.text = app.label
            pkg.text = app.pkg
            loading?.cancel()
            val cached = app.icon ?: icons.get(app.pkg)
            icon.setImageDrawable(cached?.newDrawable(resources) ?: host.packageManager.defaultActivityIcon)
            if (cached == null) {
                loading = dialog.lifecycleScope.launch {
                    val drawable = withContext(Dispatchers.IO) {
                        try {
                            host.packageManager.getApplicationIcon(app.pkg)
                        } catch (_: PackageManager.NameNotFoundException) {
                            host.packageManager.defaultActivityIcon
                        }
                    }
                    drawable.constantState?.let { icons.put(app.pkg, it) }
                    icon.setImageDrawable(drawable)
                }
            }
        }
    }
}
