package com.supernova.agent

import android.app.DatePickerDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.widget.TextViewCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Date
import java.util.concurrent.ConcurrentHashMap

internal const val FROM_SETTINGS = "from_history_settings"
internal const val FROM_TIMELINE = "from_timeline"

internal class NotificationTimelineActivity : AppCompatActivity() {
    private val history by lazy { NotificationHistory.get(this) }
    private val applications = ConcurrentHashMap<String, AlertApp>()
    private val selected = linkedMapOf<Long, AlertRow>()
    private val adapter = AlertAdapter(selected, ::open, ::select)
    private var source: AlertApp? = null
    private var day: LocalDate? = null
    private var removed = false
    private var earliest = 0L
    private var loading: Job? = null
    private var more = false
    private var dialog: AlertDialog? = null

    private val list by lazy { RecyclerView(this) }
    private val title by lazy { caption(21, true).apply { oneLine() } }
    private val picker by lazy { glyph(R.drawable.ch_select, R.string.timeline_pick) { selection(!adapter.selecting) } }
    private val refresh by lazy { glyph(R.drawable.ch_refresh, R.string.timeline_refresh) { reload() } }
    private val settings by lazy { glyph(R.drawable.ch_settings, R.string.timeline_settings, tap = ::openSettings) }
    private val search by lazy { EditText(this) }
    private val clear by lazy { glyph(R.drawable.ch_close, R.string.timeline_clear) { search.text.clear() } }
    private val apps by lazy { chip { showApps() } }
    private val dates by lazy { chip { showDate() } }
    private val removedOnly by lazy {
        chip {
            removed = !removed
            reload()
        }
    }
    private val loadingBar by lazy { ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal) }
    private val empty by lazy { caption(16, color = R.color.ch_faint) }
    private val remedy by lazy { MaterialButton(this) }
    private val ask by lazy { MaterialButton(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val root = stack()
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val area = insets.getInsets(WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.ime() or WindowInsetsCompat.Type.displayCutout())
            root.setPadding(area.left, area.top, area.right, area.bottom)
            insets
        }
        onBackPressedDispatcher.addCallback(this) {
            if (adapter.selecting) selection(false) else finish()
        }
        val top = stack(false)
        top.place(glyph(R.drawable.ch_back, R.string.input_back) { onBackPressedDispatcher.onBackPressed() }, 48, 48)
        top.place(title, 0, -2, 1f, start = 4)
        top.place(picker, 48, 48)
        top.place(refresh, 48, 48)
        top.place(settings, 48, 48)
        root.place(top, top = 6, start = 5, end = 6)

        val searchBar = stack(false).apply { background = rounded(R.color.ch_card, 16, true) }
        search.apply {
            background = null
            setSingleLine()
            setHint(R.string.timeline_search)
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
                reload(debounce = true)
            }
        }
        clear.isVisible = false
        searchBar.place(search, 0, 48, 1f)
        searchBar.place(clear, 48, 48)
        root.place(searchBar, top = 8, start = 16, end = 16)
        val filters = stack(false)
        filters.place(apps, -2, 44, start = 16)
        filters.place(dates, -2, 44, start = 8)
        filters.place(removedOnly, -2, 44, start = 8, end = 16)
        root.place(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(filters)
        }, top = 10)
        loadingBar.isIndeterminate = true
        root.place(loadingBar, -1, 4, top = 4)
        empty.gravity = Gravity.CENTER
        empty.isVisible = false
        remedy.isVisible = false
        root.place(empty, top = 18, start = 22, end = 22)
        root.place(remedy, top = 8, start = 46, end = 46)
        val layout = LinearLayoutManager(this)
        list.layoutManager = layout
        list.adapter = adapter
        list.itemAnimator = null
        list.setPadding(px(14), 0, px(14), px(16))
        list.clipToPadding = false
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(view: RecyclerView, dx: Int, dy: Int) {
                if (more && layout.findLastVisibleItemPosition() >= adapter.itemCount - 7) load()
            }
        })
        root.place(list, -1, 0, 1f)
        ask.setText(R.string.timeline_ask)
        ask.setIconResource(R.drawable.ch_mark)
        ask.iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
        ask.setOnClickListener { dialog = reviewAlerts(selected.values.toList()) }
        root.place(ask, -1, 56, start = 16, end = 16, bottom = 12)
        root.isFocusableInTouchMode = true
        root.requestFocus()
        selection(false)
    }

    override fun onStart() {
        super.onStart()
        reload()
    }

    override fun onStop() {
        loading?.cancel()
        dialog?.dismiss()
        dialog = null
        selection(false)
        super.onStop()
    }

    private fun openSettings() {
        if (intent.getBooleanExtra(FROM_SETTINGS, false)) finish()
        else startActivity(Intent(this, NotificationHistoryActivity::class.java).putExtra(FROM_TIMELINE, true))
    }

    private fun chip(action: () -> Unit) = caption(14, true).apply {
        gravity = Gravity.CENTER
        maxWidth = px(180)
        oneLine()
        setPadding(px(13), 0, px(13), 0)
        setOnClickListener { action() }
    }

    private fun TextView.style(value: String, active: Boolean, arrow: Boolean) {
        text = value
        isSelected = active
        background = press(18, if (active) R.color.ch_chip else R.color.ch_card)
        setTextColor(getColor(if (active) R.color.ch_accent else R.color.ch_ink))
        if (arrow) {
            setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ch_down, 0)
            compoundDrawablePadding = px(3)
            TextViewCompat.setCompoundDrawableTintList(this, ColorStateList.valueOf(currentTextColor))
        }
    }

    private fun reload(debounce: Boolean = false) {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.CREATED)) return
        loading?.cancel()
        adapter.clear()
        more = false
        apps.style(source?.label ?: getString(R.string.timeline_apps), source != null, true)
        dates.style(day?.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM))
            ?: getString(R.string.timeline_day), day != null, true)
        removedOnly.style(getString(R.string.timeline_removed_only), removed, false)
        load(debounce)
    }

    private fun message(text: Int, button: Int = 0, action: () -> Unit = {}) {
        empty.isVisible = text != 0
        if (text != 0) empty.setText(text)
        remedy.isVisible = button != 0
        if (button != 0) {
            remedy.setText(button)
            remedy.setOnClickListener { action() }
        }
    }

    private fun load(debounce: Boolean = false) {
        more = false
        message(0)
        loadingBar.visibility = View.VISIBLE
        val filter = NotificationFilter(source?.pkg, search.text.toString().trim())
        val zone = ZoneId.systemDefault()
        val window = alertWindow(day, removed, zone)
        val before = adapter.last
        loading = lifecycleScope.launch {
            try {
                if (debounce) delay(100)
                if (!hasAlertAccess()) {
                    message(R.string.timeline_denied, R.string.history_access) { startActivity(alertAccessIntent()) }
                    return@launch
                }
                if (before == null) {
                    val since = withContext(Dispatchers.IO) { history.availableSince() }
                    if (since == null) {
                        message(R.string.timeline_off, R.string.timeline_settings, ::openSettings)
                        return@launch
                    }
                    earliest = since
                }
                val (rows, next) = withContext(Dispatchers.IO) {
                    val page = history.page(filter, window, 40, before) { ensureActive() }
                    val clock = android.text.format.DateFormat.getTimeFormat(this@NotificationTimelineActivity)
                    val today = LocalDate.now(zone)
                    var last = before?.date(zone)
                    page.rows.map { alert ->
                        ensureActive()
                        val date = alert.date(zone)
                        val heading = if (date == last) null else dayTitle(date, today)
                        last = date
                        AlertRow(alert, application(alert.pkg), heading, clock.format(Date(alert.time)))
                    } to page.more
                }
                adapter.append(rows)
                more = next
                if (adapter.itemCount == 0) {
                    if (filter.query.isBlank() && source == null && day == null && !removed) {
                        message(R.string.timeline_empty)
                    } else message(R.string.chat_no_match, R.string.timeline_reset) {
                        day = null
                        source = null
                        removed = false
                        if (search.text.isEmpty()) reload() else search.text.clear()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                message(R.string.history_error, R.string.timeline_retry) { load() }
            } finally {
                if (isActive) loadingBar.visibility = View.INVISIBLE
            }
        }
    }

    private fun application(pkg: String) = applications.getOrPut(pkg) { packageManager.alertApp(pkg) }

    private fun dayTitle(date: LocalDate, today: LocalDate): String {
        val formatted = date.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM))
        val prefix = when (date) {
            today -> R.string.chat_today
            today.minusDays(1) -> R.string.chat_yesterday
            else -> return formatted
        }
        return getString(R.string.timeline_title_day, getString(prefix), formatted)
    }

    private fun showApps() {
        if (!hasAlertAccess() || !apps.isEnabled) return
        apps.isEnabled = false
        lifecycleScope.launch {
            try {
                val entries = withContext(Dispatchers.IO) {
                    history.sources().map(::application).sortedBy { it.label.lowercase() }
                }
                if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@launch
                val labels = listOf(getString(R.string.timeline_apps)) + entries.map { it.label + "\n" + it.pkg }
                dialog = MaterialAlertDialogBuilder(this@NotificationTimelineActivity).setTitle(R.string.history_apps)
                    .setSingleChoiceItems(labels.toTypedArray(), 1 + entries.indexOfFirst { it.pkg == source?.pkg }) { d, i ->
                        source = entries.getOrNull(i - 1)
                        d.dismiss()
                        reload()
                    }.create().secureShow()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Toast.makeText(this@NotificationTimelineActivity, R.string.history_error, Toast.LENGTH_SHORT).show()
            } finally {
                apps.isEnabled = true
            }
        }
    }

    private fun showDate() {
        val initial = day ?: LocalDate.now()
        val picker = DatePickerDialog(this, { _, year, month, date ->
            day = LocalDate.of(year, month + 1, date)
            reload()
        }, initial.year, initial.monthValue - 1, initial.dayOfMonth)
        picker.datePicker.minDate = minOf(earliest, System.currentTimeMillis())
        picker.datePicker.maxDate = System.currentTimeMillis()
        picker.setButton(DatePickerDialog.BUTTON_NEUTRAL, getString(R.string.timeline_day)) { _, _ ->
            day = null
            reload()
        }
        picker.show()
    }

    private fun selection(active: Boolean) {
        if (!active) selected.clear()
        adapter.selecting = active
        picker.setImageResource(if (active) R.drawable.ch_close else R.drawable.ch_select)
        picker.contentDescription = getString(if (active) R.string.timeline_clear_selection else R.string.timeline_pick)
        picker.tooltipText = picker.contentDescription
        refresh.isVisible = !active
        settings.isVisible = !active
        title.text = if (active) getString(R.string.timeline_selected, selected.size) else getString(R.string.history_title)
        ask.isVisible = selected.isNotEmpty()
    }

    private fun select(row: AlertRow) {
        val id = row.alert.id
        if (selected.remove(id) == null) {
            if (alertRequest(getString(R.string.timeline_default_question),
                    selected.values.map { it.alert } + row.alert) == null) {
                Toast.makeText(this, R.string.timeline_shorten, Toast.LENGTH_LONG).show()
                return
            }
            selected[id] = row
        }
        selection(selected.isNotEmpty())
    }

    private fun open(row: AlertRow) {
        if (adapter.selecting) return select(row)
        val panel = stack().apply {
            setPadding(px(24), px(8), px(24), px(22))
            preview(row, detail = true)
        }
        dialog = MaterialAlertDialogBuilder(this)
            .setView(ScrollView(this).apply { addView(panel) })
            .setNegativeButton(android.R.string.cancel, null)
            .setNeutralButton(R.string.timeline_select) { _, _ -> select(row) }
            .setPositiveButton(R.string.timeline_ask) { _, _ -> dialog = reviewAlerts(listOf(row)) }
            .create().secureShow()
    }
}
