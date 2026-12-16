package com.supernova.agent

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.json.JSONArray

internal class FilesActivity : ToolActivity(R.string.files) {
    private lateinit var rule: Spinner
    private lateinit var prefix: EditText
    private lateinit var list: TextView
    private lateinit var status: TextView
    private lateinit var pick: MaterialButton
    private lateinit var apply: MaterialButton
    private lateinit var stop: MaterialButton
    private lateinit var undo: MaterialButton
    private var plan = emptyList<Change>()
    private var tree: Uri? = null
    private var job: Job? = null
    private val prefs by lazy { getSharedPreferences("folder", MODE_PRIVATE) }
    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@registerForActivityResult
        tree = uri
        val option = Rule.entries[rule.selectedItemPosition]
        val name = prefix.text.toString()
        work {
            val (all, changes) = withContext(Dispatchers.IO) {
                FolderStore(applicationContext, uri, coroutineContext).plan(option, name)
            }
            status.text = getString(R.string.files_count, changes.size, all - changes.size)
            list.text = changes.joinToString("\n")
            plan = changes
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        label(R.string.folder_help)
        rule = Spinner(this).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item,
                listOf(R.string.by_date, R.string.by_type, R.string.by_hash, R.string.by_name).map(::getString))
            minimumHeight = dp(60)
            content.addView(this, -1, -2)
        }
        prefix = EditText(this).apply {
            setHint(R.string.name_pattern)
            isSingleLine = true
            setText("File")
            doAfterTextChanged { reset() }
            content.addView(this, -1, -2)
        }
        rule.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                prefix.isVisible = Rule.entries[position] == Rule.RENAME
                reset()
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }
        label(R.string.run_mode)
        val mode = content.choices(ApprovalMode.entries.map { getString(it.title) }, RunSettings(this).read().mode.ordinal)
        label(R.string.run_file_help)
        pick = button(R.string.choose_folder, primary = true) { picker.launch(null) }
        status = label()
        apply = button(R.string.apply_files, primary = true) {
            val batch = plan
            val uri = tree ?: return@button
            fun executePlan() {
                work {
                    val done = withContext(Dispatchers.IO) {
                        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        val previous = prefs.getString("tree", null)?.let(Uri::parse)
                        contentResolver.takePersistableUriPermission(uri, flags)
                        try {
                            FolderStore(applicationContext, uri, coroutineContext).apply(batch)
                        } finally { releaseUnused(flags, uri, previous) }
                    }
                    status.text = getString(R.string.files_done, done, batch.size - done)
                }
            }
            if (mode.selectedItemPosition == ApprovalMode.MANUAL.ordinal) {
                confirm(R.string.apply_files, getString(R.string.do_check) + "\n\n" + batch.joinToString("\n"),
                    R.string.apply_files, ::executePlan)
            } else executePlan()
        }
        stop = button(R.string.files_stop) { job?.cancel() }
        undo = button(R.string.undo_files) {
            val records = JSONArray(prefs.getString("records", "[]"))
            if (records.length() == 0) return@button
            val uri = Uri.parse(prefs.getString("tree", null))
            val labels = (0 until records.length()).joinToString("\n") { records.getJSONObject(it).getString("label") }
            confirm(R.string.undo_files, getString(R.string.undo_check) + "\n\n" + labels, R.string.undo_files) {
                work {
                    val done = withContext(Dispatchers.IO) {
                        FolderStore(applicationContext, uri, coroutineContext).undo(records).also {
                            releaseUnused(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION, uri)
                        }
                    }
                    status.text = getString(R.string.files_done, done, records.length())
                }
            }
        }
        list = label()
        render(false)
    }

    private fun releaseUnused(flags: Int, vararg owned: Uri?) {
        val keep = if (prefs.getString("records", "[]") == "[]") null else prefs.getString("tree", null)
        contentResolver.persistedUriPermissions.filter {
            it.uri in owned && it.uri.toString() != keep
        }
            .forEach { runCatching { contentResolver.releasePersistableUriPermission(it.uri, flags) } }
    }

    private fun reset() {
        if (!::list.isInitialized) return
        plan = emptyList()
        list.text = ""
        status.text = ""
        apply.isVisible = false
    }

    private fun render(busy: Boolean) {
        rule.isEnabled = !busy
        prefix.isEnabled = !busy
        pick.isEnabled = !busy
        apply.isVisible = !busy && plan.isNotEmpty()
        undo.isVisible = !busy && prefs.getString("records", "[]") != "[]"
        stop.isVisible = busy
    }

    private fun work(task: suspend () -> Unit) {
        if (!lock.tryLock()) return
        reset()
        render(true)
        status.setText(R.string.files_scan)
        job = lifecycleScope.launch {
            try {
                task()
            } catch (e: CancellationException) {
                status.setText(R.string.files_cancelled)
                throw e
            } catch (_: TooManyFiles) {
                status.setText(R.string.files_limit)
            } catch (_: Exception) {
                status.setText(R.string.files_error)
            } finally {
                lock.unlock()
                render(false)
            }
        }
    }

    private companion object { val lock = Mutex() }
}
