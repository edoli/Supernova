package com.supernova.agent

import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class SkillsActivity : ToolActivity(R.string.skills_title) {
    private val store by lazy { SkillStore(applicationContext) }
    private var entries = emptyList<SkillEntry>()
    private var editing = false
    private var dirty: () -> Boolean = { false }
    private var exporting: String? = null
    private val importer = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val skill = withContext(Dispatchers.IO) {
                runCatching { checkNotNull(contentResolver.openInputStream(uri)).use(AgentSkill::read) }.getOrNull()
            }
            if (skill == null) toast(R.string.skill_invalid)
            else editor(skill, imported = true)
        }
    }
    private val exporter = registerForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) { uri ->
        val name = exporting
        exporting = null
        if (uri == null || name == null) return@registerForActivityResult
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val skill = store.list().single { it.skill.name == name }.skill
                    checkNotNull(contentResolver.openOutputStream(uri, "wt")).use { it.write(skill.markdown().toByteArray()) }
                }.isSuccess
            }
            toast(if (ok) R.string.saved else R.string.save_error)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        exporting = savedInstanceState?.getString("exporting")
        onBackPressedDispatcher.addCallback(this) { back() }
        refresh()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("exporting", exporting)
    }

    private fun back() {
        when {
            !editing -> finish()
            dirty() -> confirm(R.string.skill_discard, getString(R.string.skill_discard_info), android.R.string.ok) { refresh() }
            else -> refresh()
        }
    }

    private fun toast(id: Int) = Toast.makeText(this, id, Toast.LENGTH_SHORT).show()

    private fun refresh() {
        editing = false
        dirty = { false }
        supportActionBar?.setTitle(R.string.skills_title)
        content.removeAllViews()
        lifecycleScope.launch {
            entries = withContext(Dispatchers.IO) { store.list() }
            if (editing) return@launch
            label(R.string.skills_info)
            val actions = row()
            button(R.string.skill_create, actions, true) { editor(null) }
            button(R.string.skill_import, actions) { importer.launch(arrayOf("*/*")) }
            val counter = label()
            var count = entries.count { it.enabled }
            fun update() { counter.text = getString(R.string.skill_list_note, count, entries.size) }
            update()
            for (entry in entries) {
                val skill = entry.skill
                val panel = row()
                panel.gravity = android.view.Gravity.CENTER_VERTICAL
                val enabled = MaterialSwitch(this@SkillsActivity).apply {
                    text = skill.name
                    textSize = 16f
                    isChecked = entry.enabled
                    minimumHeight = dp(52)
                    contentDescription = getString(R.string.skill_enabled, skill.name)
                    setOnCheckedChangeListener { _, on ->
                        store.enable(skill.name, on)
                        count += if (on) 1 else -1
                        update()
                    }
                }
                panel.addView(enabled, LinearLayout.LayoutParams(0, -2, 2.3f).apply { marginEnd = dp(12) })
                button(R.string.skill_edit, panel) { editor(skill) }.contentDescription =
                    getString(R.string.skill_edit_label, skill.name)
                val origin = when {
                    !entry.builtin -> R.string.skill_custom
                    entry.edited -> R.string.skill_changed
                    else -> R.string.skill_builtin
                }
                label().apply {
                    text = listOf(getString(origin), skill.description).joinToString(" · ")
                    setPadding(0, 0, 0, dp(16))
                }
            }
            scroll.scrollTo(0, 0)
        }
    }

    private fun editor(initial: AgentSkill?, imported: Boolean = false) {
        editing = true
        val existing = if (imported) null else entries.find { it.skill.name == initial?.name }
        content.removeAllViews()
        supportActionBar?.title = existing?.skill?.name ?: getString(R.string.skill_create)
        label(R.string.skill_help)
        if (existing == null) label(R.string.skill_added_note)
        fun field(hint: Int, value: String?, lines: Int) = EditText(this).apply {
            setHint(hint)
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            inputType = InputType.TYPE_CLASS_TEXT or if (lines > 1) InputType.TYPE_TEXT_FLAG_MULTI_LINE
                else InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            minLines = lines
            maxLines = if (lines == 1) 1 else 18
            setText(value.orEmpty())
            gravity = android.view.Gravity.START or android.view.Gravity.TOP
            setPadding(dp(4), dp(14), dp(4), dp(14))
            content.addView(this, -1, -2)
        }
        val name = field(R.string.skill_name, initial?.name, 1).apply { isEnabled = existing == null }
        val desc = field(R.string.skill_description, initial?.description, 2)
        val body = field(R.string.skill_body, initial?.body, 7)
        dirty = {
            imported || name.text.toString() != initial?.name.orEmpty() ||
                desc.text.toString() != initial?.description.orEmpty() || body.text.toString() != initial?.body.orEmpty()
        }
        label(R.string.skill_rules)
        button(R.string.skill_save, primary = true) {
            val skill = runCatching {
                AgentSkill(name.text.toString().trim(), desc.text.toString().trim(), body.text.toString().trim())
            }.getOrNull() ?: return@button toast(R.string.skill_rules)
            val replace = entries.any { it.skill.name == skill.name }
            if (replace && existing == null && !imported) return@button toast(R.string.skill_duplicate)
            if (!replace && entries.size >= SkillStore.MAX_COUNT) return@button toast(R.string.skill_limit)
            fun save() {
                runCatching { store.save(skill, replace) }.onSuccess { toast(R.string.saved); refresh() }
                    .onFailure { toast(R.string.save_error) }
            }
            if (imported && replace) confirm(R.string.skill_replace, getString(R.string.skill_replace_info, skill.name),
                R.string.skill_save, ::save)
            else save()
        }
        if (existing != null) {
            val actions = row()
            button(R.string.skill_export, actions) {
                if (dirty()) return@button toast(R.string.skill_save_first)
                exporting = existing.skill.name
                exporter.launch("SKILL.md")
            }
            if (existing.edited) {
                val action = if (existing.builtin) R.string.skill_reset else R.string.skill_delete
                val info = if (existing.builtin) R.string.skill_reset_info else R.string.skill_delete_info
                button(action, actions) {
                    confirm(action, getString(info), action) { store.remove(existing); refresh() }
                }
            }
        }
        scroll.scrollTo(0, 0)
    }
}
