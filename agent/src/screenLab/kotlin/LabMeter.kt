package com.supernova.agent

import android.net.TrafficStats
import android.os.Process
import kotlinx.coroutines.delay
import org.json.JSONObject

/** Batch deltas include signaling, WebRTC media and control traffic on the app UID. */
internal class LabMeter {
    private val uid = Process.myUid()
    private var warmTx = -1L
    private var warmRx = -1L

    fun beginWarm() {
        warmTx = TrafficStats.getUidTxBytes(uid)
        warmRx = TrafficStats.getUidRxBytes(uid)
    }

    suspend fun run(task: suspend () -> Unit): JSONObject {
        val tx = TrafficStats.getUidTxBytes(uid)
        val rx = TrafficStats.getUidRxBytes(uid)
        val start = now()
        task()
        delay(500) // Same tail for each group, not included in per-task latency.
        val sent = TrafficStats.getUidTxBytes(uid)
        val received = TrafficStats.getUidRxBytes(uid)
        check(tx>=0 && rx>=0 && sent>=tx && received>=rx)
        return JSONObject().put("meterMs",now()-start).put("tx",sent-tx).put("rx",received-rx)
            .put("warmTx",if (warmTx in tx..sent) sent-warmTx else -1L)
            .put("warmRx",if (warmRx in rx..received) received-warmRx else -1L)
    }
}
