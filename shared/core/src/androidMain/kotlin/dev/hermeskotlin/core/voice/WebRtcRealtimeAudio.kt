package dev.hermeskotlin.core.voice

import android.content.Context
import android.media.AudioManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.DataChannel
import org.webrtc.ExternalAudioProcessingFactory
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.AudioProcessingComponentState
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * An ElevenLabs call's audio through WebRTC's echo canceller (AEC3), noise suppressor and gain control: the same
 * microphone, speaker and processing as the GPT-Live call ([AndroidLiveCall]), with the voice coming from the
 * socket instead of a peer.
 *
 * WebRTC only runs its audio while a call has a stream to send and one to play, so this holds one with itself: two
 * peer connections in one factory, the microphone sent from one to the other over the phone's own network, none of
 * it leaving the phone. The audio processing is [ExternalAudioProcessingFactory]'s, which runs two hooks of ours
 * inside it ([RealtimeApm]):
 * - before the echo canceller looks at what is about to be played (render pre-processing), the voice from the socket
 *   is written over it, so the canceller's reference is exactly what the speaker plays, and that is what plays;
 * - after the echo canceller, noise suppressor and gain control (capture post-processing), the microphone is read,
 *   resampled to 24 kHz and cut into 20 ms frames for the socket.
 * What the second connection receives (the microphone once more) is never heard: its volume is zero and the voice is
 * written over the playout anyway.
 */
internal class WebRtcRealtimeAudio(private val context: Context) : RealtimeAudio, RealtimeApm.Target {
    private val voice = VoiceQueue()
    private val framer = PcmFramer(AndroidRealtimeCall.SAMPLE_RATE / 1000 * AndroidRealtimeCall.FRAME_MS)
    private var resampler: PcmResampler? = null
    private var onMicFrame: (ByteArray) -> Unit = {}

    @Volatile private var closed = false
    @Volatile private var muted = false
    @Volatile private var micLevel = 0f
    @Volatile private var loudAt = 0L
    @Volatile private var captureRate = 0
    @Volatile private var renderRate = 0
    private val capturing = CompletableDeferred<Unit>()
    private val rendering = CompletableDeferred<Unit>()

    private var adm: JavaAudioDeviceModule? = null
    private var factory: PeerConnectionFactory? = null
    private var sender: PeerConnection? = null
    private var receiver: PeerConnection? = null
    private var source: org.webrtc.AudioSource? = null
    private var processing = ""

    override suspend fun start(onMicFrame: (ByteArray) -> Unit) {
        this.onMicFrame = onMicFrame
        AndroidLiveCall.initialize(context)
        // WebRTC's echo canceller rather than the phone's, as on the GPT-Live call: with the voice on the speaker,
        // many phones' cancellers go half-duplex and all but mute the microphone while it talks.
        val adm = JavaAudioDeviceModule.builder(context)
            .setUseHardwareAcousticEchoCanceler(false)
            .setUseHardwareNoiseSuppressor(false)
            .createAudioDeviceModule()
        this.adm = adm
        val factory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(adm)
            .setAudioProcessingFactory(RealtimeApm.factory())
            // The two ends meet on the phone itself: loopback counts, and the network isn't waited for.
            .setOptions(PeerConnectionFactory.Options().apply { disableNetworkMonitor = true })
            .createPeerConnectionFactory()
        this.factory = factory
        RealtimeApm.attach(this)

        val senderUp = CompletableDeferred<Unit>()
        val receiverUp = CompletableDeferred<Unit>()
        val sender = factory.createPeerConnection(loopbackConfig(), LoopbackObserver(senderUp)) ?: error("Couldn't set up the call audio.")
        this.sender = sender
        val receiver = factory.createPeerConnection(loopbackConfig(), LoopbackObserver(receiverUp)) ?: error("Couldn't set up the call audio.")
        this.receiver = receiver

        val source = factory.createAudioSource(
            MediaConstraints().apply {
                for (name in listOf("googEchoCancellation", "googNoiseSuppression", "googAutoGainControl", "googHighpassFilter")) {
                    mandatory += MediaConstraints.KeyValuePair(name, "true")
                }
            },
        )
        this.source = source
        val track = factory.createAudioTrack("mic", source)
        sender.addTransceiver(track, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, listOf("mic")))

        val offer = sender.makeSdp { sender.createOffer(it, MediaConstraints()) }
        sender.setSdp { sender.setLocalDescription(it, offer) }
        sender.gathered()
        val offered = sender.localDescription?.description ?: error("Couldn't set up the call audio.")
        receiver.setSdp { receiver.setRemoteDescription(it, SessionDescription(SessionDescription.Type.OFFER, offered)) }
        // The microphone coming back is never heard.
        receiver.transceivers.forEach { (it.receiver.track() as? org.webrtc.AudioTrack)?.setVolume(0.0) }
        val answer = receiver.makeSdp { receiver.createAnswer(it, MediaConstraints()) }
        receiver.setSdp { receiver.setLocalDescription(it, answer) }
        receiver.gathered()
        val answered = receiver.localDescription?.description ?: error("Couldn't set up the call audio.")
        sender.setSdp { sender.setRemoteDescription(it, SessionDescription(SessionDescription.Type.ANSWER, answered)) }

        // Recording starts once the two are connected, playout once the receiving end is set up. Unless both run
        // through the processing, the phone's echo canceller is used instead.
        withTimeoutOrNull(CONNECT_MS) {
            senderUp.await()
            receiverUp.await()
        } ?: error("the loopback didn't connect")
        withTimeoutOrNull(AUDIO_START_MS) { capturing.await() } ?: error("the microphone didn't reach the echo canceller")
        withTimeoutOrNull(AUDIO_START_MS) { rendering.await() } ?: error("the speaker didn't reach the echo canceller")
        processing = runCatching { processingStatus(factory, adm) }.getOrDefault("state unknown")
    }

    // From the speaker's thread, inside the audio processing: what is about to be played, at [rate].
    override fun render(samples: Int, rate: Int, buffer: ByteBuffer) {
        renderRate = rate
        val out = buffer.order(ByteOrder.nativeOrder()).asFloatBuffer()
        val pcm = voice.pull(samples, rate)
        for (i in 0 until minOf(samples, out.capacity())) out.put(i, pcm[i].toFloat())
        rendering.complete(Unit)
    }

    // From the microphone's thread, inside the audio processing: the microphone with the echo taken out, at [rate].
    override fun capture(samples: Int, rate: Int, buffer: ByteBuffer) {
        captureRate = rate
        capturing.complete(Unit)
        if (closed) return
        val floats = buffer.order(ByteOrder.nativeOrder()).asFloatBuffer()
        val pcm = ShortArray(minOf(samples, floats.capacity())) { floatS16ToShort(floats.get(it)) }
        val current = resampler?.takeIf { it.from == rate } ?: PcmResampler(rate, AndroidRealtimeCall.SAMPLE_RATE).also { resampler = it }
        framer.push(current.process(pcm)) { frame ->
            val bytes = AndroidRealtimeCall.pcm16Bytes(frame)
            micLevel = if (muted) 0f else AndroidLiveCall.level(bytes)
            if (!muted && !closed) onMicFrame(bytes)
        }
    }

    override fun play(pcm: ByteArray) {
        if (!closed) voice.offer(pcm)
    }

    override fun flush() {
        voice.flush()
        loudAt = 0
    }

    override fun playedMs(): Long = voice.playedMs()

    override fun speaking(): Boolean {
        val now = System.currentTimeMillis()
        if (voice.pending()) loudAt = now
        return now - loudAt < AndroidRealtimeCall.SPEAKING_HANGOVER_MS
    }

    override fun micLevel(): Float = if (muted) 0f else micLevel

    override fun setMuted(muted: Boolean) {
        // The microphone keeps running through the echo canceller, so it stays adapted; its frames just aren't sent.
        this.muted = muted
        if (muted) micLevel = 0f
    }

    override fun status(): String {
        val property = (context.getSystemService(Context.AUDIO_SERVICE) as AudioManager).getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
        return "WebRTC audio, device $property Hz, processing in $captureRate Hz out $renderRate Hz, $processing"
    }

    override fun close() {
        if (closed) return
        closed = true
        RealtimeApm.detach(this)
        voice.flush()
        sender?.close()
        receiver?.close()
        // Each peer frees its own tracks; freeing them again crashes in native code.
        sender?.dispose()
        receiver?.dispose()
        source?.dispose()
        factory?.dispose()
        adm?.release()
        sender = null
        receiver = null
        source = null
        factory = null
        adm = null
    }

    private fun loopbackConfig() = PeerConnection.RTCConfiguration(emptyList()).apply {
        sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.DISABLED
    }

    /** Waits for this end's candidates, so its description carries them. */
    private suspend fun PeerConnection.gathered() {
        withTimeoutOrNull(GATHER_MS) {
            while (iceGatheringState() != PeerConnection.IceGatheringState.COMPLETE) delay(GATHER_POLL_MS)
        }
    }

    private class LoopbackObserver(private val connected: CompletableDeferred<Unit>) : PeerConnection.Observer {
        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
            if (state == PeerConnection.PeerConnectionState.CONNECTED) connected.complete(Unit)
        }

        override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) = Unit
        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) = Unit
        override fun onIceCandidate(candidate: IceCandidate) = Unit
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
        override fun onAddStream(stream: MediaStream) = Unit
        override fun onRemoveStream(stream: MediaStream) = Unit
        override fun onDataChannel(channel: DataChannel) = Unit
        override fun onRenegotiationNeeded() = Unit
        override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) = Unit
    }

    private companion object {
        // Short: when it fails, the call falls back to the phone's echo canceller, and the person is waiting.
        const val GATHER_MS = 2_000L
        const val GATHER_POLL_MS = 20L
        const val CONNECT_MS = 4_000L
        const val AUDIO_START_MS = 2_000L

        /** Which of WebRTC's processing and the phone's is on, in a line. */
        fun processingStatus(factory: PeerConnectionFactory, adm: JavaAudioDeviceModule): String {
            val software = factory.audioProcessingState
            fun AudioProcessingComponentState?.describe() = this?.effective?.name?.lowercase() ?: "unknown"
            val platform = adm.platformAudioProcessingState
            return "AEC ${software.echoCancellation.describe()}, NS ${software.noiseSuppression.describe()}, " +
                "AGC ${software.autoGainControl.describe()}, platform AEC available ${platform.echoCancellation.isAvailable} " +
                "active ${platform.echoCancellation.isActive}, platform NS active ${platform.noiseSuppression.isActive}"
        }
    }
}

/**
 * The audio processing every [WebRtcRealtimeAudio] call's factory gets: WebRTC's own (one per app, as
 * [ExternalAudioProcessingFactory] holds it), with hooks before the echo canceller sees the playout and after the
 * microphone is cleaned up. The hooks are set once and kept: the library can't take one back safely, and must never
 * be destroyed, as its native side keeps the freed processing. They pass to whichever call is on ([attach]).
 */
internal object RealtimeApm {
    /** The call the hooks pass to. */
    interface Target {
        fun render(samples: Int, rate: Int, buffer: ByteBuffer)

        fun capture(samples: Int, rate: Int, buffer: ByteBuffer)
    }

    @Volatile private var target: Target? = null
    private var made: ExternalAudioProcessingFactory? = null

    /** The factory, made once WebRTC is loaded ([AndroidLiveCall.initialize]). */
    @Synchronized
    fun factory(): ExternalAudioProcessingFactory = made ?: ExternalAudioProcessingFactory().also {
        it.setRenderPreProcessing(Render)
        it.setCapturePostProcessing(Capture)
        made = it
    }

    @Synchronized
    fun attach(call: Target) {
        target = call
    }

    @Synchronized
    fun detach(call: Target) {
        if (target === call) target = null
    }

    private object Render : ExternalAudioProcessingFactory.AudioProcessing {
        override fun initialize(sampleRateHz: Int, numChannels: Int) = Unit
        override fun reset(newRate: Int) = Unit

        override fun process(numBands: Int, numFrames: Int, buffer: ByteBuffer) {
            // An exception must not reach the native audio thread that called this.
            try {
                val call = target
                if (call != null) {
                    call.render(numFrames, numFrames * 100, buffer)
                } else {
                    // No call: nothing plays, least of all the microphone coming back over the loopback.
                    val out = buffer.order(ByteOrder.nativeOrder()).asFloatBuffer()
                    for (i in 0 until minOf(numFrames, out.capacity())) out.put(i, 0f)
                }
            } catch (_: Throwable) {
            }
        }
    }

    private object Capture : ExternalAudioProcessingFactory.AudioProcessing {
        override fun initialize(sampleRateHz: Int, numChannels: Int) = Unit
        override fun reset(newRate: Int) = Unit

        override fun process(numBands: Int, numFrames: Int, buffer: ByteBuffer) {
            // A 10 ms block: its rate follows from its length. An exception must not reach the native audio thread.
            try {
                target?.capture(numFrames, numFrames * 100, buffer)
            } catch (_: Throwable) {
            }
        }
    }
}

/** Creates an SDP and waits for it; cancellable, so a callback that never comes doesn't hold the call up. */
private suspend fun PeerConnection.makeSdp(start: (SdpObserver) -> Unit): SessionDescription = suspendCancellableCoroutine { continuation ->
    start(object : SdpObserver {
        override fun onCreateSuccess(description: SessionDescription) = continuation.resume(description)
        override fun onCreateFailure(error: String?) = continuation.resumeWithException(IllegalStateException(error ?: "Couldn't set up the call audio."))
        override fun onSetSuccess() = Unit
        override fun onSetFailure(error: String?) = Unit
    })
}

/** Applies an SDP and waits for it. */
private suspend fun PeerConnection.setSdp(start: (SdpObserver) -> Unit): Unit = suspendCancellableCoroutine { continuation ->
    start(object : SdpObserver {
        override fun onSetSuccess() = continuation.resume(Unit)
        override fun onSetFailure(error: String?) = continuation.resumeWithException(IllegalStateException(error ?: "Couldn't set up the call audio."))
        override fun onCreateSuccess(description: SessionDescription) = Unit
        override fun onCreateFailure(error: String?) = Unit
    })
}
