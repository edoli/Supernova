package com.supernova.agent

import android.content.ClipData
import android.content.ClipboardManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Build
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import java.text.DateFormat
import java.util.Date

internal class ChatAdapter(private val host: TaskActivity) : ListAdapter<Turn, ChatAdapter.Holder>(
    object : DiffUtil.ItemCallback<Turn>() {
        override fun areItemsTheSame(oldItem: Turn, newItem: Turn) = oldItem.id == newItem.id
        override fun areContentsTheSame(oldItem: Turn, newItem: Turn) = oldItem == newItem
    }
) {
    inner class Holder(val box: LinearLayout) : RecyclerView.ViewHolder(box) {
        val earlier = host.caption(14, true, R.color.ch_accent)
        val question = host.caption(16)
        val body = host.caption(16)
        val status = host.caption(13, false, R.color.ch_faint)
        val actions = host.stack(false)
        private var selected: Turn? = null
        private val cancel = host.glyph(R.drawable.ch_stop, R.string.task_stop, 11) {
            selected?.let(host::cancelScheduled)
        }

        init {
            with(host) {
                box.layoutParams = RecyclerView.LayoutParams(-1, -2)
                earlier.gravity = Gravity.CENTER
                earlier.background = press()
                earlier.setText(R.string.chat_earlier)
                earlier.setOnClickListener { loadMore() }
                box.place(earlier, -1, 48)
                val row = stack(false)
                row.gravity = Gravity.END
                row.setPadding(px(36), 0, 0, 0)
                question.apply {
                    setPadding(px(16), px(12), px(16), px(12))
                    background = rounded(R.color.ch_chip, 21)
                    setTextIsSelectable(true)
                }
                row.place(question, -2)
                box.place(row, top = 16)
                val label = stack(false)
                val star = ImageView(host).apply {
                    setImageResource(R.drawable.ch_mark)
                    imageTintList = ColorStateList.valueOf(getColor(R.color.ch_accent))
                }
                label.place(star, 19, 19)
                label.place(caption(14, true).apply { setText(R.string.chat_assistant) }, start = 7)
                box.place(label, top = 23, bottom = 9)
                status.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                val state = stack(false)
                state.place(status, 0, -2, 1f)
                state.place(cancel, 44, 44)
                box.place(state)
                body.setTextIsSelectable(true)
                body.setLineSpacing(px(5).toFloat(), 1f)
                box.place(body)
                actions.place(glyph(R.drawable.ch_copy, R.string.chat_copy, 13) {
                    val text = selected?.report?.plain() ?: return@glyph
                    getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Supernova", text))
                    if (Build.VERSION.SDK_INT < 33) Toast.makeText(host, R.string.chat_copied, Toast.LENGTH_SHORT).show()
                }, 44, 44)
                actions.place(glyph(R.drawable.ch_save, R.string.chat_export, 13) {
                    selected?.let { export(it) }
                }, 44, 44)
                for (i in 0 until actions.childCount) (actions.getChildAt(i) as ImageView).imageTintList =
                    ColorStateList.valueOf(getColor(R.color.ch_faint))
                box.place(actions, top = 3)
            }
        }

        fun bind(turn: Turn, first: Boolean) {
            selected = turn
            cancel.isVisible = turn.pending
            earlier.isVisible = first && host.hasEarlier
            question.text = turn.question
            val report = turn.report
            body.isVisible = report != null
            body.text = report?.let(::formatted)
            actions.isVisible = report != null
            status.text = when (turn.state) {
                "queued" -> host.getString(R.string.scheduled, DateFormat.getDateTimeInstance().format(Date(turn.time)))
                "running" -> host.getString(R.string.task_wait)
                "done", "interactive", "error" -> turn.trace
                "cancelled" -> host.getString(R.string.task_cancelled)
                else -> host.getString(planMessage(turn.state))
            }
            status.isVisible = status.text.isNotBlank()
            (status.parent as View).isVisible = status.isVisible || turn.pending
        }
    }
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(host.stack())
    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(getItem(position), position == 0)

    private fun formatted(report: Report) = SpannableStringBuilder().apply {
        fun bold(text: String) { append(text, StyleSpan(Typeface.BOLD), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
        val answer = report.answer.trim()
        var from = 0
        for (match in emphasis.findAll(answer)) {
            append(answer, from, match.range.first)
            bold(match.groupValues[1])
            from = match.range.last + 1
        }
        append(answer, from, answer.length)
        if (isEmpty()) bold(report.title)
        for (section in report.sections) {
            append("\n\n")
            bold(section.heading)
            section.bullets.forEach { append("\n• ").append(it) }
        }
        report.sources.forEachIndexed { i, source ->
            append("\n\n[${i + 1}] ").append(source.label).append("\n").append(source.url)
        }
    }

    private val emphasis = Regex("""\*\*([^*\n]+)\*\*""")
}
