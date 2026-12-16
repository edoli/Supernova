package com.supernova.agent

import android.content.Context
import android.content.SharedPreferences
import androidx.work.CoroutineWorker
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

// The WorkManager database only needs the ID. Prompts and results stay in bounded local history.
internal class Tasks(private val context: Context) {
    val prefs: SharedPreferences = context.getSharedPreferences("tasks", Context.MODE_PRIVATE)
    private val work = WorkManager.getInstance(context)
    fun get(id: String) = prefs.getString(id, null)?.let(::JSONObject)
    fun history() = prefs.all.values.mapNotNull { (it as? String)?.let(::JSONObject) }
        .sortedByDescending { it.getLong("created") }

    // Interactive tool executions are never enqueued. Only the final answer can be restored.
    fun completed(request: JSONObject, response: JSONObject): String = synchronized(lock) {
        val id = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val task = JSONObject().put("id", id).put("request", request).put("created", now)
            .put("time", now).put("state", "done").put("result", response)
        check(newEntry().putString(id, task.toString()).commit())
        id
    }

    fun submit(request: JSONObject, time: Long): String = synchronized(lock) {
        val job = OneTimeWorkRequestBuilder<TaskWorker>()
            .setInitialDelay(maxOf(0L, time - System.currentTimeMillis()), TimeUnit.MILLISECONDS).build()
        val id = job.id.toString()
        val task = JSONObject().put("id", id).put("request", request).put("created", System.currentTimeMillis())
            .put("time", time).put("state", "queued")
        check(newEntry().putString(id, task.toString()).commit())
        work.enqueue(job)
        id
    }

    private fun newEntry(): SharedPreferences.Editor {
        val update = prefs.edit()
        val previous = history()
        if (previous.size >= 20) {
            val remove = previous.lastOrNull { it.getString("state") !in setOf("queued", "running") }
                ?: error("Queue full")
            update.remove(remove.getString("id"))
        }
        return update
    }

    fun transition(id: String, state: String, result: JSONObject? = null): Boolean = synchronized(lock) {
        val task = get(id) ?: return false
        if (task.getString("state") !in setOf("queued", "running")) return false
        task.put("state", state)
        if (result != null) task.put("result", result)
        prefs.edit().putString(id, task.toString()).commit()
    }

    fun cancel(id: String) {
        if (transition(id, "cancelled")) work.cancelWorkById(UUID.fromString(id))
    }

    fun clear() = synchronized(lock) {
        history().forEach { cancel(it.getString("id")) }
        prefs.edit().clear().commit()
    }

    private companion object { val lock = Any() }
}

class TaskWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val tasks = Tasks(applicationContext)
        val key = id.toString()
        val job = tasks.get(key) ?: return Result.failure()
        // Never resend an already-started request after process death or a scheduler retry.
        if (job.optString("state") != "queued" || !tasks.transition(key, "running")) {
            tasks.transition(key, "failed")
            return Result.failure()
        }
        return try {
            val response = PlanResponses.request(applicationContext, job.getJSONObject("request"))
            response.report()
            tasks.transition(key, "done", response)
            Result.success()
        } catch (e: PlanFailure) {
            tasks.transition(key, e.reason)
            Result.failure()
        } catch (e: CancellationException) {
            tasks.transition(key, "cancelled")
            throw e
        } catch (_: Exception) {
            tasks.transition(key, "failed")
            Result.failure()
        }
    }
}
