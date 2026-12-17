package com.supernova.agent

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException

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
