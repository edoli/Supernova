// Adapted from colonelpanic8/freefall b563e18. See FREEFALL-LICENSE.
package com.supernova.agent

import android.os.Handler
import android.os.Looper
import android.util.Log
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

internal class IceGathering {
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

    suspend fun await(): Boolean =
        withTimeoutOrNull(3_000L) {
            // Android can report COMPLETE before delivering the initial interfaces and never repeat it.
            if (!completedWithCandidates.await()) {
                firstCandidate.await()
                // Allow the remaining addresses to join the single, non-trickled offer.
                delay(150L)
            }
        } != null
}

internal class SkydivePeer(
    private val factory: PeerConnectionFactory,
) : Closeable {
    private val gathering = IceGathering()
    private val opened = CompletableDeferred<Unit>()
    private val created = CompletableDeferred<Unit>()
    private val closed = AtomicBoolean()
    private val handler = Handler(Looper.getMainLooper())
    private val disconnectTimeout = Runnable { if (!closed.get()) disconnected() }
    val events = Channel<String>(128)

    @Volatile var connected = false
        private set

    private fun disconnected(error: Throwable = LabFailure("disconnect")) {
        handler.removeCallbacks(disconnectTimeout)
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
                Log.i(TAG, "ICE state=$state")
                when (state) {
                    PeerConnection.IceConnectionState.FAILED, PeerConnection.IceConnectionState.CLOSED -> {
                        disconnected()
                    }

                    PeerConnection.IceConnectionState.DISCONNECTED -> {
                        startDisconnectTimer()
                    }

                    PeerConnection.IceConnectionState.CONNECTED, PeerConnection.IceConnectionState.COMPLETED -> {
                        handler.removeCallbacks(
                            disconnectTimeout,
                        )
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
                Log.i(TAG, "PeerConnection state=$newState")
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
            ?: throw LabFailure("peer")
    private val source = factory.createVideoSource(true)
    private val track = factory.createVideoTrack("freefall-screen", source)
    private val audioSource = factory.createAudioSource(MediaConstraints())
    private val audio = factory.createAudioTrack("freefall-audio", audioSource)
    private var channel: DataChannel? = null

    suspend fun connect(answerOffer: suspend (String) -> String) {
        connection.setAudioPlayout(false)
        listen(false)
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
            throw LabFailure("peer")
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
                    if (closed.get()) return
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
                    val bytes = ByteArray(buffer.data.remaining())
                    buffer.data.get(bytes)
                    val message = bytes.toString(Charsets.UTF_8)
                    if (!created.isCompleted) {
                        val event = runCatching { org.json.JSONObject(message) }.getOrNull()
                        when (event?.optString("type")) {
                            "session.created" -> created.complete(Unit)
                            "error" -> disconnected(LabFailure("peer"))
                            "session.closed" -> disconnected(LabFailure("peer"))
                        }
                    }
                    events.trySend(message)
                }
            },
        )
        val sdp =
            kotlinx.coroutines.withTimeout(5_000L) {
                val offer = createDescription { connection.createOffer(it, MediaConstraints()) }
                applyDescription { connection.setLocalDescription(it, offer) }
                val complete = gathering.await()
                if (opened.isCancelled) throw LabFailure("disconnect")
                val description = connection.localDescription?.description ?: throw LabFailure("peer")
                val count = description.lineSequence().count { it.startsWith("a=candidate:") }
                Log.i(TAG, "ICE gathering complete=$complete candidates=$count")
                if (count == 0) throw LabFailure("ice")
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
        Log.i(TAG, "WebRTC data channel opened and session.created received")
        source.capturerObserver.onCapturerStarted(true)
    }

    fun listen(enabled: Boolean) {
        if (!closed.get()) audio.setEnabled(enabled)
    }

    fun frame(frame: VideoFrame) {
        source.capturerObserver.onFrameCaptured(frame)
    }

    fun send(text: String): Boolean = channel?.send(DataChannel.Buffer(ByteBuffer.wrap(text.toByteArray()), false)) == true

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
        const val TAG = "ScreenLabPeer"
        const val DISCONNECT_GRACE_MS = 8_000L
    }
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
                    continuation.resumeWithException(IllegalStateException(error ?: "Offer creation failed."))
                }

                override fun onSetFailure(error: String?) = Unit
            },
        )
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
                    continuation.resumeWithException(IllegalStateException(error ?: "Session description was rejected."))
                }
            },
        )
    }
}

