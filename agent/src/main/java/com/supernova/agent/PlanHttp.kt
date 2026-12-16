package com.supernova.agent

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.BufferedSource
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException

internal class PlanFailure(val reason: String) : IOException(reason)

internal object PlanHttp {
    const val AUTH = "https://auth.openai.com"
    const val RESOURCE = "https://api.openai.com/v1"
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .callTimeout(225, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    suspend fun form(path: String, vararg fields: Pair<String, String>): JSONObject {
        val body = FormBody.Builder().apply { fields.forEach { (k, v) -> add(k, v) } }.build()
        return json(Request.Builder().url(AUTH + path).post(body).build())
    }

    suspend fun json(request: Request) = read(request) { source ->
        val limit = 4_000_000L
        if (source.request(limit)) throw PlanFailure("response")
        val value = source.readUtf8()
        if (value.isBlank()) JSONObject() else JSONObject(value)
    }

    suspend fun <T> read(request: Request, parse: (BufferedSource) -> T): T =
        suspendCancellableCoroutine { result ->
            val call = client.newCall(request)
            result.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    result.resumeWithException(PlanFailure("network"))
                }

                override fun onResponse(call: Call, response: Response) {
                    result.resumeWith(runCatching {
                        response.use {
                            if (!it.isSuccessful) {
                                val body = runCatching { JSONObject(it.peekBody(32768).string()) }.getOrNull()
                                val code = body?.optJSONObject("error")?.optString("code") ?: body?.optString("error")
                                throw PlanFailure(failure(it.code, code))
                            }
                            parse(checkNotNull(it.body).source())
                        }
                    })
                }
            })
        }

    fun failure(status: Int, code: String?) = when {
        code == "invalid_grant" || status == 401 -> "login"
        code == "subscription_sharing_usage_limit_exceeded" || status == 429 -> "limit"
        code == "subscription_sharing_user_not_eligible" || status == 403 -> "permission"
        code == "model_not_found" -> "model"
        status >= 500 -> "network"
        else -> "response"
    }
}
