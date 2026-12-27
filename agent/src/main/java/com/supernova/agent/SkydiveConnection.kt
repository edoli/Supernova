/* Adapted from colonelpanic8/freefall b563e18.
MIT License

Copyright (c) 2026 Ivan Malison

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
*/
package com.supernova.agent

import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack.MediaType
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoFrame
import java.io.Closeable
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private class SkydiveIceGathering {
    private val firstCandidate = CompletableDeferred<Unit>()
    private val completedWithCandidates = CompletableDeferred<Boolean>()

    fun candidate() {
        firstCandidate.complete(Unit)
    }

    fun complete() {
        completedWithCandidates.complete(firstCandidate.isCompleted)
    }

    fun fail(error: Throwable) {
        completedWithCandidates.completeExceptionally(error)
        firstCandidate.completeExceptionally(error)
    }

    suspend fun await() {
        withTimeoutOrNull(3_000L) {
            // Android can report COMPLETE before delivering the initial interfaces and never repeat it.
            if (!completedWithCandidates.await()) {
                firstCandidate.await()
                // Allow the remaining addresses to join the single, non-trickled offer.
                delay(150L)
            }
        }
    }
}

internal class SkydiveConnection(
    private val factory: PeerConnectionFactory,
) : Closeable {
    private val gathering = SkydiveIceGathering()
    private val opened = CompletableDeferred<Unit>()
    private val created = CompletableDeferred<Unit>()
    private val closed = AtomicBoolean()
    private val handler = Handler(Looper.getMainLooper())
    private val disconnectTimeout = Runnable { if (!closed.get()) disconnected() }
    val events = Channel<JSONObject>(128)
    @Volatile var checking = false
        private set
    @Volatile var blocked = false
        private set

    @Volatile private var failure: PlanFailure? = null
    @Volatile var connected = false
        private set

    fun connectionFailure() = if (checking || blocked) PlanFailure("skydive_blocked")
        else failure ?: PlanFailure("skydive_connection")

    @Synchronized
    private fun disconnected(reason: String = "skydive_connection") {
        if (closed.get() || failure != null) return
        handler.removeCallbacks(disconnectTimeout)
        val error = PlanFailure(if (checking || blocked) "skydive_blocked" else reason)
        if (error.reason == "skydive_blocked") blocked = true
        failure = error
        connected = false
        gathering.fail(error)
        opened.completeExceptionally(error)
        created.completeExceptionally(error)
        events.close(error)
    }

    private val observer =
        object : PeerConnection.Observer {
            override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit

            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
                when (state) {
                    PeerConnection.IceConnectionState.FAILED, PeerConnection.IceConnectionState.CLOSED -> {
                        disconnected()
                    }

                    PeerConnection.IceConnectionState.DISCONNECTED -> {
                        startDisconnectTimer()
                    }

                    PeerConnection.IceConnectionState.CONNECTED, PeerConnection.IceConnectionState.COMPLETED -> {
                        handler.removeCallbacks(disconnectTimeout)
                    }

                    else -> {
                        return
                    }
                }
            }

            override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit

            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
                if (state == PeerConnection.IceGatheringState.COMPLETE) gathering.complete()
            }

            override fun onIceCandidate(candidate: IceCandidate) {
                gathering.candidate()
            }

            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit

            override fun onAddStream(stream: MediaStream) = Unit

            override fun onRemoveStream(stream: MediaStream) = Unit

            override fun onDataChannel(channel: DataChannel) = Unit

            override fun onRenegotiationNeeded() = Unit

            override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
                when (newState) {
                    PeerConnection.PeerConnectionState.FAILED, PeerConnection.PeerConnectionState.CLOSED -> disconnected()
                    PeerConnection.PeerConnectionState.DISCONNECTED -> startDisconnectTimer()
                    PeerConnection.PeerConnectionState.CONNECTED -> handler.removeCallbacks(disconnectTimeout)
                    else -> Unit
                }
            }
        }

    private fun startDisconnectTimer() {
        if (!closed.get()) {
            handler.removeCallbacks(disconnectTimeout)
            handler.postDelayed(disconnectTimeout, DISCONNECT_GRACE_MS)
        }
    }

    private val connection =
        factory.createPeerConnection(PeerConnection.RTCConfiguration(emptyList()), observer)
            ?: throw PlanFailure("skydive_connection")
    private val source = factory.createVideoSource(true)
    private val track = factory.createVideoTrack("freefall-screen", source)
    private val audioSource = factory.createAudioSource(MediaConstraints())
    private val audio = factory.createAudioTrack("freefall-audio", audioSource)
    private var channel: DataChannel? = null

    suspend fun connect(answerOffer: suspend (String) -> String) {
        connection.setAudioPlayout(false)
        audio.setEnabled(false)
        connection.addTransceiver(audio)
        val video =
            connection.addTransceiver(
                track,
                RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY),
            )
        val codecs =
            factory.getRtpSenderCapabilities(MediaType.MEDIA_TYPE_VIDEO).codecs.filter {
                it.name.equals("rtx", true) || (it.name.equals("H264", true) && it.parameters["packetization-mode"] == "1")
            }
        if (codecs.none { it.name.equals("H264", true) } || video.setCodecPreferences(codecs).isError) {
            throw PlanFailure("skydive")
        }
        val dc =
            connection.createDataChannel(
                "",
                DataChannel.Init().apply {
                    negotiated = true
                    ordered = true
                    id = 0
                },
            )
        channel = dc
        dc.registerObserver(
            object : DataChannel.Observer {
                override fun onBufferedAmountChange(previousAmount: Long) = Unit

                override fun onStateChange() {
                    if (closed.get() || failure != null) return
                    when (dc.state()) {
                        DataChannel.State.OPEN -> {
                            connected = true
                            opened.complete(Unit)
                        }

                        DataChannel.State.CLOSING, DataChannel.State.CLOSED -> {
                            disconnected()
                        }

                        else -> {
                            return
                        }
                    }
                }

                override fun onMessage(buffer: DataChannel.Buffer) {
                    if (closed.get()) return
                    if (buffer.data.remaining() > 65_536) return disconnected("skydive_protocol")
                    val bytes = ByteArray(buffer.data.remaining())
                    buffer.data.get(bytes)
                    val event = runCatching { JSONObject(bytes.toString(Charsets.UTF_8)) }
                        .getOrNull() ?: return disconnected("skydive_protocol")
                    when (event.optString("type")) {
                        "session.created" -> created.complete(Unit)
                        "error" -> {
                            // Error messages can echo the user's task, credentials or screen text.
                            // Record only known categories, never the event or its arbitrary fields.
                            val reason = serviceFailure(event)
                            android.util.Log.w("SupernovaSkydive", "Server error category=$reason created=${created.isCompleted}")
                            return disconnected(reason)
                        }
                        "session.closed" -> return disconnected()
                        "computer.safety.started" -> checking = true
                        "computer.safety.finished" -> {
                            if (event.optString("outcome") == "blocked") blocked = true
                            checking = false
                        }
                        // A confirmation can trail another action in a batch or arrive during review.
                        // Latch it before queuing so a timeout or disconnect cannot trigger a retry.
                        "computer.commands" -> if (hasSkydiveConfirmation(event)) blocked = true
                    }
                    // Never silently drop a safety signal or replay an old command on overload.
                    if (!events.trySend(event).isSuccess) disconnected("skydive_protocol")
                }
            },
        )
        val sdp =
            kotlinx.coroutines.withTimeout(5_000L) {
                val offer = createDescription { connection.createOffer(it, MediaConstraints()) }
                applyDescription { connection.setLocalDescription(it, offer) }
                gathering.await()
                if (opened.isCancelled) throw connectionFailure()
                val description = connection.localDescription?.description ?: throw connectionFailure()
                val count = description.lineSequence().count { it.startsWith("a=candidate:") }
                if (count == 0) throw connectionFailure()
                description
            }
        val answer =
            kotlinx.coroutines.withTimeout(12_000L) {
                answerOffer(sdp)
            }
        kotlinx.coroutines.withTimeout(9_000L) {
            applyDescription { connection.setRemoteDescription(it, SessionDescription(SessionDescription.Type.ANSWER, answer)) }
            opened.await()
            created.await()
        }
        source.capturerObserver.onCapturerStarted(true)
    }

    fun frame(frame: VideoFrame) {
        source.capturerObserver.onFrameCaptured(frame)
    }

    fun send(data: JSONObject) {
        val bytes = data.toString().toByteArray()
        if (bytes.size > 65_536) throw PlanFailure("skydive_protocol")
        if (!connected || channel?.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false)) != true)
            throw connectionFailure()
    }

    // A replan closes this channel immediately after rejecting the pending command.
    // Give the local queue a bounded chance to flush. This is not a server acknowledgement.
    suspend fun flushReceipt() {
        withTimeoutOrNull(250L) {
            while (connected && (channel?.bufferedAmount() ?: 0L) > 0L) delay(10L)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        handler.removeCallbacks(disconnectTimeout)
        connected = false
        channel?.run {
            unregisterObserver()
            close()
            dispose()
        }
        events.close()
        source.capturerObserver.onCapturerStopped()
        connection.close()
        connection.dispose()
        track.dispose()
        source.dispose()
        audio.dispose()
        audioSource.dispose()
    }

    private companion object {
        const val DISCONNECT_GRACE_MS = 8_000L
    }
}

internal fun hasSkydiveConfirmation(event: JSONObject): Boolean {
    val updates = event.optJSONArray("updates") ?: return false
    for (i in 0 until updates.length()) {
        val item = updates.optJSONObject(i) ?: continue
        if (item.optString("op") != "ready") continue
        when (item.optJSONObject("command")?.optString("type")) {
            "computer.confirm", "computer.confirm.cancel" -> return true
        }
    }
    return false
}

private suspend fun createDescription(start: (SdpObserver) -> Unit): SessionDescription =
    suspendCancellableCoroutine { continuation ->
        start(
            object : SdpObserver {
                override fun onCreateSuccess(description: SessionDescription) {
                    continuation.resume(description)
                }

                override fun onSetSuccess() = Unit

                override fun onCreateFailure(error: String?) {
                    continuation.resumeWithException(PlanFailure("skydive_connection"))
                }

                override fun onSetFailure(error: String?) = Unit
            },
        )
    }

internal fun serviceFailure(event: JSONObject): String {
    val error = event.optJSONObject("error") ?: event
    val fields = listOf("code", "type", "message", "param", "error").joinToString(" ") {
        error.optString(it).take(500)
    }.lowercase()
    fun mentions(vararg words: String) = words.any(fields::contains)
    return when {
        mentions("safety", "policy", "blocked", "prohibited") -> "skydive_blocked"
        mentions("quota", "rate_limit", "rate limit", "usage limit") -> "limit"
        mentions("unauthorized", "authentication", "invalid_token", "expired_token") -> "skydive_login"
        mentions("too long", "length", "too large", "too many tokens", "exceeds", "max_size",
            "at most", "maximum number", "characters", "shorter than") -> "skydive_size"
        mentions("invalid_request", "invalid parameter", "unsupported", "schema") -> "skydive_protocol"
        else -> "skydive_service"
    }
}

private suspend fun applyDescription(start: (SdpObserver) -> Unit) {
    suspendCancellableCoroutine { continuation ->
        start(
            object : SdpObserver {
                override fun onCreateSuccess(description: SessionDescription) = Unit

                override fun onSetSuccess() {
                    continuation.resume(Unit)
                }

                override fun onCreateFailure(error: String?) = Unit

                override fun onSetFailure(error: String?) {
                    continuation.resumeWithException(PlanFailure("skydive_connection"))
                }
            },
        )
    }
}
