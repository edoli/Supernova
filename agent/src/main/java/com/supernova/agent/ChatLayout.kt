package com.supernova.agent

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ScrollView
import androidx.core.view.GravityCompat
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.widget.TextViewCompat
import androidx.core.widget.doAfterTextChanged
import androidx.drawerlayout.widget.DrawerLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

internal class ChatLayout(private val host: TaskActivity) {
    val drawer = DrawerLayout(host)
    val main = host.stack()
    val side = host.stack()
    val title = host.caption(19, true)
    val model = host.caption(12, true, R.color.ch_faint)
    val hero = host.stack()
    val autoHint = host.caption(13, color = R.color.ch_faint)
    val list = RecyclerView(host)
    val input = EditText(host)
    val send = host.glyph(R.drawable.ch_send, R.string.chat_send, 11, host::sendOrStop)
    val mic = host.glyph(R.drawable.ch_voice, R.string.voice, 13, host::dictate)
    val viewer = host.glyph(R.drawable.ch_display, R.string.bg_view, 11, host::viewDisplay).apply {
        visibility = View.GONE
        imageTintList = ColorStateList.valueOf(host.getColor(R.color.ch_accent))
    }
    val tools = host.glyph(R.drawable.ch_plus, R.string.chat_tools, 12, host::showTools)
    val mode = host.caption(13, true, R.color.ch_faint)
    val search = EditText(host)
    val history = host.stack()
    val historyScroll = ScrollView(host)
    val account = host.menuRow(R.drawable.ch_user, R.string.chat_model, host::openAccount)
    val clear = host.glyph(R.drawable.ch_delete, R.string.clear_history, 14, host::clearAll)
    val newChat = host.glyph(R.drawable.ch_new, R.string.chat_new, tap = host::newChat)
    private val composer = host.stack()
    private val heroContainer: View

    init {
        with(host) {
            main.setBackgroundColor(getColor(R.color.ch_bg))
            side.setBackgroundColor(getColor(R.color.ch_card))
            drawer.addView(main, -1, -1)
            drawer.addView(side, DrawerLayout.LayoutParams(px(352), -1, GravityCompat.START))
            drawer.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
                val width = minOf(px(352), right - left - px(38))
                if (width > 0 && side.layoutParams.width != width) {
                    side.post { side.layoutParams = side.layoutParams.apply { this.width = width } }
                }
            }
            drawer.setScrimColor(0x52101328)
            drawer.setDrawerTitle(GravityCompat.START, getString(R.string.chat_label))

            val top = stack(false)
            top.setPadding(px(8), px(4), px(8), px(4))
            top.place(glyph(R.drawable.ch_menu, R.string.chat_label, 11, ::openHistory), 48, 48)
            val headingButton = stack().apply {
                gravity = Gravity.CENTER
                background = press()
                minimumHeight = px(48)
                setOnClickListener { showAccountMenu() }
            }
            this@ChatLayout.title.apply {
                text = getString(R.string.title)
                gravity = Gravity.CENTER
                oneLine()
                letterSpacing = -0.025f
            }
            model.apply {
                oneLine()
                val arrow = AppCompatResources.getDrawable(host, R.drawable.ch_down)!!.mutate()
                arrow.setBounds(0, 0, px(14), px(14))
                setCompoundDrawablesRelative(null, null, arrow, null)
                TextViewCompat.setCompoundDrawableTintList(this, ColorStateList.valueOf(getColor(R.color.ch_faint)))
                compoundDrawablePadding = px(3)
                visibility = View.GONE
            }
            headingButton.place(this@ChatLayout.title)
            headingButton.place(model, -2)
            top.place(headingButton, 0, -2, 1f, start = 4, end = 4)
            top.place(newChat, 48, 48)
            main.place(top)

            val stage = FrameLayout(host)
            list.layoutManager = LinearLayoutManager(host)
            list.setPadding(px(18), px(6), px(18), px(14))
            list.clipToPadding = false
            list.itemAnimator = null
            stage.addView(list, -1, -1)
            hero.gravity = Gravity.CENTER_HORIZONTAL
            hero.place(NovaMark(host), 128, 128)
            hero.place(caption(25, true).apply {
                gravity = Gravity.CENTER
                letterSpacing = -0.035f
                setText(R.string.chat_greeting)
            }, top = 18)
            autoHint.apply {
                gravity = Gravity.CENTER
                setText(R.string.auto_hint)
                visibility = View.GONE
            }
            hero.place(autoHint, top = 12, start = 28, end = 28)
            val empty = ScrollView(host).apply {
                isFillViewport = true
                overScrollMode = View.OVER_SCROLL_NEVER
                addView(FrameLayout(host).apply {
                    addView(hero, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
                })
            }
            stage.addView(empty, -1, -1)
            main.place(stage, -1, 0, 1f)
            heroContainer = empty

            composer.background = rounded(R.color.ch_card, 28, true)
            composer.elevation = px(4).toFloat()
            composer.outlineSpotShadowColor = 0x55413193
            composer.outlineAmbientShadowColor = 0x55413193
            composer.setPadding(px(9), px(4), px(9), px(7))
            input.apply {
                setBackgroundColor(Color.TRANSPARENT)
                setHint(R.string.chat_prompt)
                setHintTextColor(getColor(R.color.ch_faint))
                setTextColor(getColor(R.color.ch_ink))
                textSize = 16f
                minHeight = px(49)
                setPadding(px(11), px(12), px(11), px(8))
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                    InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                maxLines = 5
                filters = arrayOf(InputFilter.LengthFilter(6000))
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                isSaveEnabled = false
                doAfterTextChanged { updateSend() }
            }
            composer.place(input)
            val bar = stack(false)
            bar.place(tools, 46, 46)
            bar.place(viewer, 46, 46)
            mode.apply {
                gravity = Gravity.CENTER_VERTICAL
                oneLine()
                setPadding(px(8), 0, px(8), 0)
                val arrow = AppCompatResources.getDrawable(host, R.drawable.ch_down)!!.mutate()
                arrow.setBounds(0, 0, px(15), px(15))
                setCompoundDrawablesRelative(null, null, arrow, null)
                TextViewCompat.setCompoundDrawableTintList(this, ColorStateList.valueOf(getColor(R.color.ch_faint)))
                compoundDrawablePadding = px(4)
                background = press()
                setOnClickListener { openRunSettings() }
            }
            bar.place(mode, -2, 44)
            bar.place(View(host), 0, 1, 1f)
            bar.place(mic, 46, 46, end = 3)
            send.background = press(28, R.color.ch_brand)
            send.setOnLongClickListener { reviewDraft(); true }
            send.imageTintList = ColorStateList.valueOf(Color.WHITE)
            bar.place(send, 42, 42, end = 2)
            composer.place(bar)
            main.place(composer, start = 15, end = 15, top = 6, bottom = 14)
            updateSend()

            val heading = stack(false)
            heading.place(caption(22, true).apply { setText(R.string.chat_label) }, 0, -2, 1f, start = 10)
            heading.place(clear, 48, 48)
            heading.place(glyph(R.drawable.ch_close, android.R.string.cancel) { drawer.closeDrawers() }, 48, 48)
            side.place(heading, top = 8, start = 12, end = 8)
            search.apply {
                background = rounded(R.color.ch_bg, 16)
                setPadding(px(13), 0, px(12), 0)
                textSize = 15f
                setHint(R.string.chat_search)
                setHintTextColor(getColor(R.color.ch_faint))
                setSingleLine()
                isSaveEnabled = false
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ch_search, 0, 0, 0)
                TextViewCompat.setCompoundDrawableTintList(this, ColorStateList.valueOf(getColor(R.color.ch_faint)))
                compoundDrawablePadding = px(9)
                doAfterTextChanged { filterHistory() }
            }
            side.place(search, -1, 48, top = 12, start = 16, end = 16)
            side.place(menuRow(R.drawable.ch_new, R.string.chat_new, host::newChat), start = 10, end = 10, top = 8)
            historyScroll.addView(history, -1, -2)
            side.place(historyScroll, -1, 0, 1f, start = 10, end = 10)
            side.place(View(host).apply { setBackgroundColor(getColor(R.color.ch_line)) }, -1, 1)
            side.place(menuRow(R.drawable.ch_bell, R.string.history_title, host::notificationTimeline), start = 8, end = 8, top = 4)
            account.oneLine()
            side.place(account, start = 8, end = 8, top = 4)
            side.place(menuRow(R.drawable.ch_settings, R.string.chat_settings, host::settings), start = 8, end = 8, bottom = 6)
            drawer.addDrawerListener(object : DrawerLayout.SimpleDrawerListener() {
                override fun onDrawerOpened(drawerView: View) { hideKeyboard() }
                override fun onDrawerClosed(drawerView: View) { search.clearFocus(); hideKeyboard() }
            })
            main.isFocusableInTouchMode = true
            main.requestFocus()
        }
    }

    fun showMessages(show: Boolean) {
        heroContainer.visibility = if (show) View.GONE else View.VISIBLE
        list.visibility = if (show) View.VISIBLE else View.GONE
    }

    fun updateSend() {
        send.alpha = if (host.canStop() || input.text.isNotBlank()) 1f else 0.48f
    }
}
