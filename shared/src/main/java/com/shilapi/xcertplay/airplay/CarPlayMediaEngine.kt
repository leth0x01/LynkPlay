package com.shilapi.xcertplay.airplay

import android.util.Log
import com.shilapi.xcertplay.transport.BlockingDuplexByteStream
import java.io.Closeable
import java.io.File
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.math.BigInteger
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Identity of one CarPlay audio stream: the stream type plus its CarPlay audio type. */
data class AudioStreamId(val type: Int, val audioType: String)

/** Rendering seam for the decrypted CarPlay media streams. */
interface MediaSink {
    fun onVideoCodec(type: Int, codec: VideoCodec) {}
    fun onVideoConfig(type: Int, codecData: ByteArray) {}
    fun onVideoFrame(type: Int, naluBytes: ByteArray) {}
    /** A frame with the iPhone's frame time and its arrival time (System.nanoTime); see [ScreenStream.Listener]. */
    fun onVideoFrame(type: Int, naluBytes: ByteArray, senderNanos: Long, arrivalNanos: Long) =
        onVideoFrame(type, naluBytes)
    fun setVideoRecoveryHandler(type: Int, handler: () -> Unit) {}
    fun setVideoDiagnosticHandler(type: Int, handler: (String) -> Unit) {}
    fun onScreenStreamActive(type: Int, active: Boolean) {}
    fun onAudioStarted(id: AudioStreamId, format: AudioFormat, firstSample: Int) {}
    fun onAudioRtp(id: AudioStreamId, format: AudioFormat, rtp: ByteArray, sample: Int) {}
    fun onAudioStopped(id: AudioStreamId) {}
    fun onMicrophoneStarted(id: AudioStreamId, config: MicrophoneConfig) {}
    fun onMicrophoneStopped(id: AudioStreamId) {}
    fun onIapMessage(bytes: ByteArray) {}
}

/**
 * Concrete [AirPlayMediaHandler] that binds the screen, audio and iAP2 DataStream ports,
 * decrypts their payloads, and hands decoded media to a [MediaSink]. Telephony and speech
 * streams can additionally return a PCM microphone uplink through the sink.
 */
/**
 * Delivers a screen stream's data to [sink] only while [isCurrent]: a replaced stream's thread may still
 * be delivering when its successor starts. The check runs before each delivery, so a callback already
 * past it can still hand over one item; the successor's configuration and keyframe follow it. The iPhone
 * connects after SETUP returns the port, which is after the stream is registered as current.
 */
internal fun currentScreenListener(type: Int, sink: MediaSink, isCurrent: () -> Boolean) = object : ScreenStream.Listener {
    override fun onCodec(codec: VideoCodec) { if (isCurrent()) sink.onVideoCodec(type, codec) }
    override fun onConfig(codecData: ByteArray) { if (isCurrent()) sink.onVideoConfig(type, codecData) }
    override fun onFrame(naluBytes: ByteArray) { if (isCurrent()) sink.onVideoFrame(type, naluBytes) }
    override fun onFrame(naluBytes: ByteArray, senderNanos: Long, arrivalNanos: Long) {
        if (isCurrent()) sink.onVideoFrame(type, naluBytes, senderNanos, arrivalNanos)
    }
}

class CarPlayMediaEngine(
    private val sink: MediaSink,
    private val microphoneEnabled: Boolean = false,
    private val audioCaptureDirectory: File? = null,
) : AirPlayMediaHandler {
    internal data class StreamKey(
        val session: AirPlaySession,
        val type: Int,
        val audioType: String = "",
    )

    private data class AudioMeta(
        val type: Int,
        val format: AudioFormat,
        val connectionId: Any?,
        val playoutLatencyMs: Int,
        @Volatile var firstSample: Int? = null,
        @Volatile var originNs: Long? = null,
    ) {
        val position = FeedbackPositionMonitor(format.rtpClockRate)
    }

    private data class PendingIapTunnel(
        val bridge: AirPlayIapTunnelStream,
        val handler: (BlockingDuplexByteStream) -> Boolean,
    )

    private val streams = ConcurrentHashMap<StreamKey, Closeable>()
    private val screenOwnershipLock = Any()
    private val screenCallbacksLock = Any()
    private val pendingScreens = mutableMapOf<StreamKey, ScreenStream>()
    private val retiringScreens = mutableMapOf<StreamKey, Int>()
    internal var afterScreenPrepared: ((ScreenStream) -> Unit)? = null
    internal var beforeScreenInstall: ((ScreenStream) -> Unit)? = null
    internal var beforeScreenRegistration: ((ScreenStream) -> Unit)? = null
    // Reserve session termination atomically with removing the current generation. A concurrent
    // SETUP must not install a new screen between that removal and session.close().
    private val endingScreenSessions = Collections.newSetFromMap(WeakHashMap<AirPlaySession, Boolean>())
    private val audioMeta = ConcurrentHashMap<StreamKey, AudioMeta>()
    // Resource ownership is per session/key; sink ownership is per ID and owner identity (generation).
    private class OrdinaryAudio(
        val key: StreamKey,
        val id: AudioStreamId,
        val meta: AudioMeta,
        val audio: AudioStream,
        val capture: AudioPacketCapture?,
    ) {
        @Volatile var retired = false
        var microphoneStart: MicrophoneStart? = null
        var startingMicrophone = false // guarded by audioOutputLock
        var stopAfterMicrophoneStart = false
        lateinit var listener: AudioStream.Listener
    }
    private val ordinaryAudio = mutableMapOf<StreamKey, OrdinaryAudio>()
    private val ordinaryOwners = mutableMapOf<AudioStreamId, OrdinaryAudio>()
    private val ordinaryTransitions = mutableMapOf<AudioStreamId, OrdinaryAudio>()
    private val ordinaryRetirements = mutableMapOf<AudioStreamId, OrdinaryAudio>()
    private val retiredAudioSessions = Collections.newSetFromMap(WeakHashMap<AirPlaySession, Boolean>())
    // Only short sink calls run here, never socket/file close or thread join. Reentrant SETUP is
    // declined; reentrant retirement invalidates immediately and queues stop until delivery unwinds.
    private val audioOutputLock = Any()
    private var audioOutputDepth = 0
    private val audioStops = java.util.ArrayDeque<OrdinaryAudio>()
    private val audioMicrophoneStarts = mutableListOf<Pair<OrdinaryAudio, MicrophoneConfig>>()
    private val audioCloses = mutableListOf<Closeable>()
    private val failedAudioOutputs = mutableSetOf<AudioStreamId>()
    private val pendingIapTunnels = ConcurrentHashMap<AirPlaySession, PendingIapTunnel>()
    private val videoSettingsChannels = ConcurrentHashMap<AirPlaySession, VideoSettingsChannel>()
    private val bufferedStreams = ConcurrentHashMap<AirPlaySession, BufferedStream>()
    private val microphoneScheduler by lazy {
        ScheduledThreadPoolExecutor(1) { task -> Thread(task, "carplay-mic-start").apply { isDaemon = true } }.apply {
            removeOnCancelPolicy = true
            setKeepAliveTime(MICROPHONE_SCHEDULER_IDLE_SECONDS, TimeUnit.SECONDS)
            allowCoreThreadTimeOut(true)
        }
    }

    private class BufferedStream(val stream: BufferedAudioStream, val connectionId: Any?)

    // The sink has one type-103 renderer, even while old control sessions remain connected.
    // Never hold this lock when closing/controlling a stream: sink callbacks can reenter us.
    private val bufferedOwnershipLock = Any()
    private var bufferedOwner: AirPlaySession? = null
    private var bufferedTransition: BufferedTransition? = null
    private val retiredBufferedSessions = Collections.newSetFromMap(WeakHashMap<AirPlaySession, Boolean>())
    private class BufferedTransition(val session: AirPlaySession, val candidate: BufferedStream?) {
        var cancelled = false // guarded by bufferedOwnershipLock
        var retiring: BufferedStream? = null
    }

    private fun mayInstallBufferedLocked(session: AirPlaySession): Boolean {
        // A reentrant sink callback cannot wait for itself. Preserve its retirement barrier
        // until cleanup completes; the volatile flag requires no reverse stream-lock order.
        bufferedTransition?.takeIf { it.candidate == null && it.retiring?.stream?.outputCleanupComplete == true }
            ?.let { bufferedTransition = null }
        return !session.isClosed && session !in retiredBufferedSessions && bufferedTransition == null
    }
    @Volatile private var nextRemoteControlStreamId = FIRST_REMOTE_CONTROL_STREAM_ID
    @Volatile private var iapTunnelHandler: ((BlockingDuplexByteStream) -> Boolean)? = null

    override fun setIapTunnelHandler(handler: ((BlockingDuplexByteStream) -> Boolean)?) {
        iapTunnelHandler = handler
    }

    override fun onScreen(session: AirPlaySession, type: Int, stream: Map<String, Any?>): Int? {
        if (!session.isAuthenticated) return null
        val local = session.localAddress?.takeUnless { it.isAnyLocalAddress } ?: return null
        val peer = session.remoteAddress?.takeUnless { it.isAnyLocalAddress } ?: return null
        if (session.isClosed) return null
        val key = outputKey(session, stream) ?: return null
        val streamKey = StreamKey(session, type)
        Log.i(TAG, "airplay screen key connectionID=${unsignedPlistDecimal(stream["streamConnectionID"])}")
        val screen = ScreenStream(key, session::logDebug, bindAddress = local, expectedPeer = peer)
        val prepared = synchronized(screenOwnershipLock) {
            if (session.isClosed || session in endingScreenSessions || streamKey in retiringScreens || streamKey in pendingScreens) false
            else { pendingScreens[streamKey] = screen; true }
        }
        if (!prepared) { screen.close(); return null }
        afterScreenPrepared?.invoke(screen)
        fun isCurrentScreen(): Boolean = synchronized(screenOwnershipLock) {
            streams[streamKey] === screen && !session.isClosed
        }
        val port = try { screen.listen(
            object : ScreenStream.Listener by currentScreenListener(type, sink, isCurrent = { streams[streamKey] === screen }) {
                override fun onClosed(cause: Throwable?) {
                    Log.w(
                        TAG,
                        "screen stream ended type=$type reason=${cause?.message ?: "peer EOF"}",
                    )
                    val endedCurrent = synchronized(screenOwnershipLock) {
                        streams.remove(streamKey, screen).also { if (it) endingScreenSessions.add(session) }
                    }
                    if (endedCurrent) {
                        synchronized(screenCallbacksLock) { sink.onScreenStreamActive(type, false) }
                        session.close()
                    }
                }
            },
        ) } catch (error: Exception) {
            val cancelled = synchronized(screenOwnershipLock) { !pendingScreens.remove(streamKey, screen) }
            screen.close()
            if (cancelled || session.isClosed) return null
            throw error
        }
        beforeScreenInstall?.invoke(screen)
        var previous: Closeable? = null
        val installed = synchronized(screenOwnershipLock) {
            val pending = pendingScreens.remove(streamKey, screen)
            if (!pending || session.isClosed || session in endingScreenSessions || streamKey in retiringScreens) false else {
                beforeScreenRegistration?.invoke(screen)
                previous = streams.put(streamKey, screen)
                true
            }
        }
        // Neither socket close nor sink callbacks run under the ownership lock.
        previous?.close()
        if (!installed) { screen.close(); return null }
        synchronized(screenCallbacksLock) {
            // Pending/cancelled readers never publish handlers. Publication and retirement share
            // the callback serializer, but no sink call holds the ownership lock. Recheck between
            // calls because a sink can synchronously reenter TEARDOWN or SETUP.
            if (isCurrentScreen()) sink.setVideoDiagnosticHandler(type) {
                if (isCurrentScreen()) {
                    if (it == "first frame rendered") session.videoFrameRendered()
                    session.logDebug("Video: $it")
                }
            }
            if (isCurrentScreen()) sink.setVideoRecoveryHandler(type) {
                if (isCurrentScreen()) {
                    // The cluster requests its own screen's keyframe, not the main screen's.
                    val command = if (type == STREAM_TYPE_ALT_SCREEN) {
                        mapOf("type" to "forceKeyFrame", "params" to mapOf("uuid" to AirPlayInfoPlist.ALT_UUID))
                    } else mapOf("type" to "forceKeyFrame")
                    val sent = session.sendCommand(command)
                    session.logDebug("Video recovery: requested keyframe sent=$sent")
                }
            }
            if (isCurrentScreen()) sink.onScreenStreamActive(type, true)
        }
        return if (streams[streamKey] === screen && !session.isClosed) port else null
    }

    override fun onAudio(session: AirPlaySession, type: Int, stream: Map<String, Any?>): Map<String, Any?>? {
        if (!session.isAuthenticated) return null
        val audioType = stream["audioType"]?.toString()?.lowercase() ?: "default"
        // Concurrent streams may share a type (e.g. music, guidance and Siri can all arrive as
        // type 100); only the same (type, audioType) pair replaces a previous stream.
        val streamKey = StreamKey(session, type, audioType)
        val streamId = AudioStreamId(type, audioType)
        // Validate and prepare before touching the healthy owner. A sink callback cannot install a
        // successor while its own delivery/stop is still on the stack.
        if (synchronized(audioOutputLock) {
                audioOutputDepth != 0 || session.isClosed || session in retiredAudioSessions ||
                    streamId in ordinaryTransitions || streamId in ordinaryRetirements || streamId in failedAudioOutputs
            }) return null
        val key = outputKey(session, stream) ?: return null
        val format = AudioStreamCodec.fromFormatBits(
            (stream["audioFormat"] as? Number)?.toLong() ?: 0L,
            type,
            audioType,
        )
        Log.i(
            TAG,
            "airplay audio format type=$type audioType=$audioType codec=${format.codec} " +
                "rate=${format.sampleRate} channels=${format.channels} " +
                "formatBits=0x${java.lang.Long.toHexString((stream["audioFormat"] as? Number)?.toLong() ?: 0L)} " +
                "micPort=${(stream["dataPort"] as? Number)?.toInt() ?: 0}",
        )
        val connectionId = stream["streamConnectionID"]
        val latencyMs = (stream["audioLatencyMs"] as? Number)?.toInt() ?: 0
        val meta = AudioMeta(type, format, connectionId, latencyMs)
        val microphone = microphoneConfig(session, type, stream, format)
        if (type == STREAM_TYPE_MAIN_AUDIO && audioType != "media") {
            session.logDebug(
                "Audio: setup type=$type audioType=$audioType input=${stream["input"] ?: "none"} " +
                    "micPort=${if ((stream["dataPort"] as? Number)?.toInt()?.let { it > 0 } == true) "yes" else "no"} " +
                    "microphone=${if (microphone != null) "on" else "off"} keys=${stream.keys.sorted().joinToString(",")}" +
                    // An app call (WeChat, #718) carried vocoderInfo; the report showed only its name.
                    (stream["vocoderInfo"]?.let { " vocoderInfo=${it.toString().take(200)}" } ?: ""),
            )
        }

        val capture = audioCaptureDirectory?.let { AudioPacketCapture(it, type) }
        val clockProbe = RtpClockProbe()
        val audio = AudioStream(key, type, session::logDebug)
        val owner = OrdinaryAudio(streamKey, streamId, meta, audio, capture)
        val microphoneStart = microphone?.let { config ->
            MicrophoneStart { deliverAudio(owner) { audioMicrophoneStarts.add(owner to config) } }
        }
        owner.microphoneStart = microphoneStart
        owner.listener = object : AudioStream.Listener {
            override fun onStarted(firstSample: Int) = deliverAudio(owner) {
                meta.firstSample = firstSample
                meta.originNs = System.nanoTime()
                sink.onAudioStarted(streamId, format, firstSample)
                // The sink may have reentered TEARDOWN. The start closure checks ownership again.
                microphoneStart?.onDownlink()
            }

            override fun onRtp(rtp: ByteArray, sample: Int) = deliverAudio(owner) {
                meta.position.observeRtp(sample)
                clockProbe.observe(sample, System.nanoTime())?.let { hz ->
                    session.logDebug(
                        "Audio: rtp clock type=$type audioType=$audioType " +
                            "audioFormat=0x${java.lang.Long.toHexString((stream["audioFormat"] as? Number)?.toLong() ?: 0L)} " +
                            "measuredHz=$hz microphoneClockHz=${microphone?.opusClockRate ?: "none"}",
                    )
                }
                sink.onAudioRtp(streamId, format, rtp, sample)
            }

            override fun onPacket(wire: ByteArray, rtp: ByteArray?, sample: Int?, error: Throwable?) {
                // File I/O has its own lock; it never holds the output lock or calls the sink.
                capture?.let { synchronized(it) { if (!owner.retired) it.record(wire, rtp, sample, error) } }
            }
        }
        val ports = try {
            audio.listen(owner.listener)
        } catch (error: Exception) {
            audio.close()
            capture?.close()
            throw error
        }
        val (dataPort, controlPort) = ports
        val accepted = audioTransaction {
            if (session.isClosed || session in retiredAudioSessions || streamId in failedAudioOutputs ||
                streamId in ordinaryTransitions || streamId in ordinaryRetirements) {
                discardAudioLocked(owner)
                false
            } else {
                ordinaryTransitions[streamId] = owner
                ordinaryOwners[streamId]?.let(::retireAudioLocked)
                true
            }
        }
        // The transaction has now drained old sink cleanup OUTSIDE the output lock. The transition
        // reserves this ID throughout stop/close, including reentrant and asynchronous SETUP calls.
        val installed = accepted && audioTransaction {
            ordinaryTransitions.remove(streamId, owner)
            if (owner.retired || session.isClosed || session in retiredAudioSessions ||
                streamId in failedAudioOutputs || streamId in ordinaryRetirements) {
                discardAudioLocked(owner)
                false
            } else {
                ordinaryAudio[streamKey] = owner
                ordinaryOwners[streamId] = owner
                streams[streamKey] = audio
                audioMeta[streamKey] = meta
                true
            }
        }
        if (!installed) return null
        if (microphoneStart != null && MicrophoneStart.startsWithoutDownlink(audioType)) {
            microphoneStart.scheduleSilentStart(microphoneScheduler, MicrophoneStart.SILENT_START_MILLIS) { startNow ->
                deliverAudio(owner) {
                    if (startNow()) session.logDebug(
                        "Audio: microphone started without downlink audio type=$type audioType=$audioType " +
                            "afterMs=${MicrophoneStart.SILENT_START_MILLIS}",
                    )
                }
            }
        }
        return linkedMapOf(
            "type" to type,
            "dataPort" to dataPort,
            "controlPort" to controlPort,
            "streamConnectionID" to unsignedPlistInteger(connectionId ?: 0L),
        )
    }

    override fun onBufferedAudio(session: AirPlaySession, stream: Map<String, Any?>): Map<String, Any?>? {
        if (!session.isAuthenticated) return null
        // A buffered close can wait for a sink callback reentering ordinary teardown. Never
        // create/replace it from a callback that already holds the ordinary output monitor.
        if (synchronized(audioOutputLock) { audioOutputDepth != 0 }) return null
        if (!synchronized(bufferedOwnershipLock) { mayInstallBufferedLocked(session) }) return null
        val type = BufferedAudioStream.STREAM_TYPE
        val streamKey = StreamKey(session, type, "media")
        val key = stream["shk"] as? ByteArray
        if (key == null || key.size != 32) {
            Log.w(TAG, "buffered audio SETUP without a 32-byte shk; declined")
            return null
        }
        val format = AudioStreamCodec.fromFormatBits((stream["audioFormat"] as? Number)?.toLong() ?: 0L, type, "media")
        if (format.codec != AudioCodecKind.AAC_LC) {
            Log.w(TAG, "buffered audio format ${stream["audioFormat"]} is not AAC-LC; declined")
            return null
        }
        if (stream["ct"]?.let { it !is Number || it.toInt() != 4 } == true ||
            stream["spf"]?.let { it !is Number || it.toInt() != 1024 } == true) {
            Log.w(TAG, "buffered audio requires AAC and 1024 samples per frame; declined")
            return null
        }
        val peer = session.remoteAddress ?: return null
        val buffered = try {
            BufferedAudioStream(key, format, sink, session::logDebug, expectedPeer = peer)
        } catch (error: Exception) {
            Log.w(TAG, "buffered audio listener failed", error)
            return null
        }
        // Validate before retiring a healthy owner. Detach its registry entries first, but
        // keep a transition barrier until close has finished its final sink callback.
        val candidate = BufferedStream(buffered, stream["streamConnectionID"])
        val transition = BufferedTransition(session, candidate)
        var previous: BufferedStream? = null
        val accepted = synchronized(bufferedOwnershipLock) {
            if (!mayInstallBufferedLocked(session)) false else {
                bufferedTransition = transition
                bufferedOwner?.let { oldSession ->
                    previous = detachBufferedLocked(oldSession)
                    if (oldSession !== session) retiredBufferedSessions.add(oldSession)
                }
                transition.retiring = previous
                true
            }
        }
        if (!accepted) {
            buffered.close()
            return null
        }
        val retired = runCatching { previous?.stream?.close() }.isSuccess &&
            previous?.stream?.outputCleanupComplete != false
        val installed = synchronized(bufferedOwnershipLock) {
            val usable = retired && bufferedTransition === transition && !transition.cancelled &&
                !session.isClosed && session !in retiredBufferedSessions
            if (usable) {
                streams[streamKey] = buffered
                bufferedStreams[session] = candidate
                bufferedOwner = session
            }
            if (bufferedTransition === transition) {
                bufferedTransition = if (retired) null else BufferedTransition(session, null).also { it.retiring = previous }
            }
            usable
        }
        if (!installed) {
            buffered.close()
            return null
        }
        buffered.start()
        if (bufferedStreams[session] !== candidate) return null
        Log.i(TAG, "buffered audio stream client=${stream["clientID"]} rate=${format.sampleRate} port=${buffered.port}")
        return linkedMapOf(
            "type" to type,
            "dataPort" to buffered.port,
            "audioBufferSize" to BufferedAudioStream.AUDIO_BUFFER_BYTES,
        )
    }

    override fun onBufferedAudioControl(
        session: AirPlaySession,
        method: String,
        body: Map<String, Any?>,
    ): Map<String, Any?>? {
        if (!session.isAuthenticated) return null
        val buffered = synchronized(bufferedOwnershipLock) { bufferedStreams[session]?.stream } ?: return null
        val rtpTime = (body["rtpTime"] as? Number)?.toLong()
        val rate = when ((body["rate"] as? Number)?.toDouble()) {
            0.0 -> 0
            1.0 -> 1
            else -> null
        }
        return when (method) {
            "SETRATE", "SETRATEANCHORTIME" -> {
                if (rate == null || rate !in 0..1) null else buffered.setRate(rtpTime, rate, session.syncedNtp())
            }
            "GETANCHOR" -> buffered.anchor()
            "FLUSHBUFFERED" -> {
                (body["flushUntilTS"] as? Number)?.toLong()?.let { buffered.flush(it) }
                null
            }
            else -> null
        }
    }

    override fun onDataStream(session: AirPlaySession, stream: Map<String, Any?>): Map<String, Any?>? {
        if (!session.isAuthenticated) return null
        val uuid = (stream["clientTypeUUID"] as? String)?.uppercase() ?: return null
        if (session.videoInCar) videoDataStream(session, uuid, stream)?.let { return it }
        if (uuid != IAP_DATASTREAM_UUID) return null
        val shared = session.sharedSecret ?: return null
        val seed = unsignedPlistDecimal(stream["seed"]) ?: return null
        session.logDebug(
            "AirPlay iAP SETUP uuid=$uuid seed=$seed " +
                "streamConnectionID=${unsignedPlistDecimal(stream["streamConnectionID"]) ?: "none"}",
        )
        val key = AirPlayCrypto.hkdfSha512(
            shared,
            "DataStream-Salt$seed".toByteArray(Charsets.US_ASCII),
            DATASTREAM_OUTPUT_KEY.toByteArray(Charsets.US_ASCII),
            32,
        )
        val tunnel = IapTunnel(
            readKey = key,
            bindAddress = session.localAddress
                ?: when (session.remoteAddress) {
                    is Inet6Address -> InetAddress.getByName("::")
                    is Inet4Address -> InetAddress.getByName("0.0.0.0")
                    else -> InetAddress.getByName("0.0.0.0")
                },
        )
        val bridge = AirPlayIapTunnelStream(session, tunnel)
        val handler = iapTunnelHandler
        val port = try {
            if (handler != null) {
                val boundPort = bridge.listen()
                session.logDebug(
                    "AirPlay iAP tunnel listening address=" +
                        "${session.localAddress?.hostAddress ?: "wildcard"} port=$boundPort",
                )
                replacePendingIapTunnel(session, PendingIapTunnel(bridge, handler))
                boundPort
            } else {
                tunnel.listen(
                    object : IapTunnel.Listener {
                        override fun onIap(bytes: ByteArray) = sink.onIapMessage(bytes)

                        override fun onClosed(cause: Throwable?) {
                            Log.w(
                                TAG,
                                "iAP tunnel ended reason=${cause?.message ?: "peer EOF"}",
                            )
                            session.close()
                        }
                    },
                )
            }
        } catch (error: Throwable) {
            bridge.close()
            throw error
        }
        streams[StreamKey(session, STREAM_TYPE_DATA)] = if (handler != null) bridge else tunnel
        return linkedMapOf<String, Any?>("type" to STREAM_TYPE_DATA, "streamID" to 1L, "dataPort" to port)
            .apply {
                stream["streamConnectionID"]?.let { connectionId ->
                    this["streamConnectionID"] = unsignedPlistInteger(connectionId)
                }
            }
    }

    /**
     * Video in car: the settings channel gets its own encrypted socket; the remote control sessions that
     * carry playback have none (controlType 1), their messages arrive as commands with X-Apple-StreamID.
     */
    private fun videoDataStream(session: AirPlaySession, uuid: String, stream: Map<String, Any?>): Map<String, Any?>? {
        if (uuid in VideoInCar.REMOTE_CONTROL_UUIDS && (stream["controlType"] as? Number)?.toInt() == 1) {
            val streamId = nextRemoteControlStreamId++
            session.logTrace("video remote-control stream accepted uuid=$uuid streamID=$streamId")
            return linkedMapOf("type" to STREAM_TYPE_DATA, "streamID" to streamId)
        }
        if (uuid != VideoInCar.SETTINGS_CHANNEL_UUID) return null
        val shared = session.sharedSecret ?: return null
        val seed = unsignedPlistDecimal(stream["seed"]) ?: return null
        fun key(label: String) = AirPlayCrypto.hkdfSha512(
            shared, "DataStream-Salt$seed".toByteArray(Charsets.US_ASCII), label.toByteArray(Charsets.US_ASCII), 32,
        )
        val channel = VideoSettingsChannel(key(DATASTREAM_OUTPUT_KEY), key(DATASTREAM_INPUT_KEY)) { session.logDebug(it) }
        val port = channel.listen(session.localAddress ?: InetAddress.getByName("::"))
        videoSettingsChannels.put(session, channel)?.close()
        session.logTrace("video settings stream listening port=$port")
        return linkedMapOf<String, Any?>("type" to STREAM_TYPE_DATA, "streamID" to VIDEO_SETTINGS_STREAM_ID, "dataPort" to port)
            .apply {
                stream["streamConnectionID"]?.let { connectionId ->
                    this["streamConnectionID"] = unsignedPlistInteger(connectionId)
                }
            }
    }

    override fun onSetupResponseSent(session: AirPlaySession) {
        if (!session.isAuthenticated) return
        val pending = pendingIapTunnels.remove(session) ?: return
        val attached = try {
            pending.handler(pending.bridge)
        } catch (error: Throwable) {
            Log.w(TAG, "iAP tunnel relay attachment failed", error)
            false
        }
        if (!attached) {
            Log.w(TAG, "iAP tunnel relay attachment was rejected after SETUP")
            pending.bridge.close()
            session.close()
        }
    }

    override fun onFeedback(session: AirPlaySession): Map<String, Any?>? {
        if (!session.isAuthenticated) return null
        val active = audioMeta.entries.filter { it.key.session === session }.map { it.value }
        val buffered = bufferedStreams[session]
        if (active.isEmpty() && buffered == null) return null
        val streams = active.map { meta ->
            // sampleTime counts on the stream's RTP clock. Counted at the 48 kHz Opus decode rate,
            // a 16 kHz call stream ran 3x ahead of the audio that had arrived, 14.5 s ahead after
            // 20 s, in a call whose far end the driver could not understand (#473).
            val clockRate = meta.format.rtpClockRate
            val entry = linkedMapOf<String, Any?>(
                "type" to meta.type,
                "sampleRate" to clockRate,
            )
            val firstSample = meta.firstSample
            val originNs = meta.originNs
            if (firstSample != null && originNs != null) {
                val nowNs = System.nanoTime()
                val elapsedSec = Math.max(
                    0.0,
                    (nowNs - originNs) / 1e9 - meta.playoutLatencyMs / 1000.0,
                )
                val firstUnsigned = firstSample.toLong() and 0xffff_ffffL
                val sampleTime = (firstUnsigned + Math.round(elapsedSec * clockRate)) and
                    0xffff_ffffL
                entry["streamConnectionID"] = unsignedPlistInteger(meta.connectionId ?: 0L)
                entry["timestamp"] = session.syncedNtp()
                entry["timestampRawNs"] = nowNs
                entry["sampleTime"] = sampleTime
                meta.position.onFeedback(meta.type, entry["streamConnectionID"], sampleTime, nowNs)
                    ?.let(session::logDebug)
            }
            entry
        } + listOfNotNull(buffered?.let { it.stream.feedback(session.syncedNtp(), it.connectionId) })
        return linkedMapOf("streams" to streams)
    }

    override fun onTeardown(session: AirPlaySession, type: Int) {
        if (isScreenStreamType(type)) {
            val detached = detachScreens(session, type)
            val cleanup = { finishScreens(session, type, detached) }
            if (!deferAudioLifecycle(cleanup)) cleanup()
            return
        }
        if (type == BufferedAudioStream.STREAM_TYPE) {
            retireBuffered(session)
            return
        }
        retireOrdinaryAudio(session, type)
        if (!deferAudioLifecycle { finishTeardown(session, type) }) finishTeardown(session, type)
    }

    private fun finishTeardown(session: AirPlaySession, type: Int) {
        if (type == STREAM_TYPE_DATA) clearPendingIapTunnel(session)
        // TEARDOWN carries only the stream type; release every audioType variant of it.
        val tornDown = streams.keys.filter { it.session === session && it.type == type && it.audioType.isEmpty() }
        tornDown.forEach { key -> streams.remove(key)?.close() }
        if (isScreenStreamType(type)) sink.onScreenStreamActive(type, false)
    }

    override fun onSessionClosed(session: AirPlaySession) {
        val detached = detachScreens(session, null)
        retireOrdinaryAudio(session)
        val cleanup = { finishScreens(session, null, detached); finishSessionClosed(session) }
        if (!deferAudioLifecycle(cleanup)) cleanup()
    }

    private fun detachScreens(session: AirPlaySession, type: Int?): List<Pair<StreamKey, Closeable>> =
        synchronized(screenOwnershipLock) {
            if (type == null) endingScreenSessions.add(session)
            else {
                val key = StreamKey(session, type)
                retiringScreens[key] = (retiringScreens[key] ?: 0) + 1
            }
            val keys = (streams.keys + pendingScreens.keys).filter {
                it.session === session && isScreenStreamType(it.type) && (type == null || it.type == type)
            }.toSet()
            keys.flatMap { key ->
                listOfNotNull(streams.remove(key), pendingScreens.remove(key)).map { key to it }
            }
        }

    private fun finishScreens(session: AirPlaySession, type: Int?, detached: List<Pair<StreamKey, Closeable>>) {
        try {
            detached.forEach { it.second.close() }
            synchronized(screenCallbacksLock) {
                (if (type != null) listOf(type) else detached.map { it.first.type }.distinct())
                    .forEach { sink.onScreenStreamActive(it, false) }
            }
        } finally {
            if (type != null) synchronized(screenOwnershipLock) {
                val key = StreamKey(session, type)
                val remaining = (retiringScreens[key] ?: 1) - 1
                if (remaining == 0) retiringScreens.remove(key) else retiringScreens[key] = remaining
            }
        }
    }

    private fun finishSessionClosed(session: AirPlaySession) {
        clearPendingIapTunnel(session)
        retireBuffered(session)
        videoSettingsChannels.remove(session)?.close()
        val sessionStreams = streams.keys.filter {
            it.session === session && it.type != BufferedAudioStream.STREAM_TYPE && !isScreenStreamType(it.type)
        }
        sessionStreams.forEach { streams.remove(it)?.close() }
    }

    // A reentrant sink can close a whole session containing other media. Defer that work too:
    // even a buffered-stream close must not join a thread while the ordinary output lock is held.
    private fun deferAudioLifecycle(action: () -> Unit): Boolean = synchronized(audioOutputLock) {
        if (audioOutputDepth == 0) false else {
            audioCloses.add(Closeable { action() })
            true
        }
    }

    /** Serialize delivery and ownership; retirement barriers keep slow sink stop/close lock-free. */
    private fun <T> audioTransaction(action: () -> T): T {
        var stops = emptyList<OrdinaryAudio>()
        var microphoneStarts = emptyList<Pair<OrdinaryAudio, MicrophoneConfig>>()
        var closes = emptyList<Closeable>()
        try {
            return synchronized(audioOutputLock) {
                audioOutputDepth++
                try {
                    action()
                } finally {
                    try {
                        if (audioOutputDepth == 1) {
                            stops = audioStops.toList()
                            audioStops.clear()
                            microphoneStarts = audioMicrophoneStarts.toList()
                            audioMicrophoneStarts.clear()
                            closes = audioCloses.toList()
                            audioCloses.clear()
                        }
                    } finally {
                        audioOutputDepth--
                    }
                }
            }
        } finally {
            try {
                stops.forEach(::stopAudio)
                microphoneStarts.forEach { (owner, config) -> startMicrophone(owner, config) }
            } finally {
                closes.forEach { resource ->
                    try { resource.close() } catch (error: Exception) { Log.w(TAG, "audio resource close failed", error) }
                }
            }
        }
    }

    private fun deliverAudio(owner: OrdinaryAudio, delivery: () -> Unit) {
        audioTransaction {
            if (!owner.retired && ordinaryOwners[owner.id] === owner && !owner.key.session.isClosed) delivery()
        }
    }

    private fun discardAudioLocked(owner: OrdinaryAudio) {
        if (owner.retired) return
        owner.retired = true
        owner.microphoneStart?.cancel()
        audioCloses.add(owner.audio)
        owner.capture?.let { capture -> audioCloses.add(Closeable { synchronized(capture) { capture.close() } }) }
    }

    private fun retireAudioLocked(owner: OrdinaryAudio) {
        if (owner.retired) return
        ordinaryAudio.remove(owner.key, owner)
        streams.remove(owner.key, owner.audio)
        audioMeta.remove(owner.key, owner.meta)
        if (ordinaryOwners.remove(owner.id, owner)) {
            ordinaryRetirements[owner.id] = owner
            audioStops.add(owner)
        }
        discardAudioLocked(owner)
    }

    private fun startMicrophone(owner: OrdinaryAudio, config: MicrophoneConfig) {
        val current = synchronized(audioOutputLock) {
            if (owner.retired || ordinaryOwners[owner.id] !== owner || owner.key.session.isClosed) false else {
                owner.startingMicrophone = true
                true
            }
        }
        if (!current) return
        try {
            sink.onMicrophoneStarted(owner.id, config)
        } finally {
            val stop = synchronized(audioOutputLock) {
                owner.startingMicrophone = false
                owner.stopAfterMicrophoneStart.also { owner.stopAfterMicrophoneStart = false }
            }
            if (stop) stopAudio(owner)
        }
    }

    private fun stopAudio(old: OrdinaryAudio) {
        // Starting a microphone can itself block/reenter. Retirement stays reserved until that
        // call returns, so an asynchronous/reentrant teardown cannot stop-then-resurrect the uplink.
        if (synchronized(audioOutputLock) {
                if (old.startingMicrophone) {
                    old.stopAfterMicrophoneStart = true
                    true
                } else false
            }) return
        // Android microphone stop closes UDP and joins its worker. Keep the retirement reservation,
        // not a monitor, across these calls; no generation can publish/deliver this ID until done.
        try {
            try {
                if (old.microphoneStart != null) sink.onMicrophoneStopped(old.id)
            } finally {
                sink.onAudioStopped(old.id)
            }
        } catch (error: Exception) {
            synchronized(audioOutputLock) { failedAudioOutputs.add(old.id) }
            Log.w(TAG, "audio output cleanup failed id=${old.id}", error)
        } finally {
            synchronized(audioOutputLock) { ordinaryRetirements.remove(old.id, old) }
        }
    }

    private fun retireOrdinaryAudio(session: AirPlaySession, type: Int? = null) {
        audioTransaction {
            if (type == null) retiredAudioSessions.add(session)
            ordinaryTransitions.values.filter { it.key.session === session && (type == null || it.key.type == type) }
                .toList().forEach(::discardAudioLocked)
            ordinaryAudio.values.filter { it.key.session === session && (type == null || it.key.type == type) }
                .toList().forEach(::retireAudioLocked)
        }
    }

    /** Removes ownership before a close that may block on delivery or invoke the sink. */
    private fun detachBufferedLocked(session: AirPlaySession): BufferedStream? {
        val previous = bufferedStreams.remove(session)
        previous?.let { streams.remove(StreamKey(session, BufferedAudioStream.STREAM_TYPE, "media"), it.stream) }
        if (bufferedOwner === session) bufferedOwner = null
        return previous
    }

    private fun retireBuffered(session: AirPlaySession) {
        var pending: BufferedStream? = null
        var retirement: BufferedTransition? = null
        val previous = synchronized(bufferedOwnershipLock) {
            bufferedTransition?.takeIf { it.session === session }?.let {
                it.cancelled = true
                pending = it.candidate
                // The SETUP thread still owns the barrier while it closes the earlier owner.
            }
            detachBufferedLocked(session).also {
                if (it != null && bufferedTransition == null) {
                    retirement = BufferedTransition(session, null).also { barrier -> barrier.retiring = it }
                    bufferedTransition = retirement
                }
            }
        }
        // Bind/detach now, not when a deferred task finally runs. The captured barrier prevents
        // a later SETUP from publishing until these exact resources have completed output cleanup.
        val cleanup: () -> Unit = {
            try {
                pending?.stream?.close()
                previous?.stream?.close()
            } finally {
                synchronized(bufferedOwnershipLock) {
                    if (retirement != null && bufferedTransition === retirement &&
                        previous?.stream?.outputCleanupComplete == true) bufferedTransition = null
                }
            }
        }
        if (!deferAudioLifecycle(cleanup)) cleanup()
    }

    private fun replacePendingIapTunnel(session: AirPlaySession, next: PendingIapTunnel) {
        val previous = pendingIapTunnels.put(session, next)
        previous?.bridge?.close()
    }

    private fun clearPendingIapTunnel(session: AirPlaySession? = null) {
        if (session == null) {
            val pending = pendingIapTunnels.values.toList()
            pendingIapTunnels.clear()
            pending.forEach { it.bridge.close() }
            return
        }
        pendingIapTunnels.remove(session)?.bridge?.close()
    }

    private fun outputKey(session: AirPlaySession, stream: Map<String, Any?>): ByteArray? {
        return dataStreamKey(session, stream, DATASTREAM_OUTPUT_KEY)
    }

    private fun microphoneConfig(
        session: AirPlaySession,
        type: Int,
        stream: Map<String, Any?>,
        format: AudioFormat,
    ): MicrophoneConfig? {
        if (!microphoneEnabled || type != STREAM_TYPE_MAIN_AUDIO) return null
        if (!wantsMicrophone(format.audioType, stream)) return null
        val port = (stream["dataPort"] as? Number)?.toInt() ?: return null
        if (port !in 1..65535) return null
        val host = session.remoteAddress ?: return null
        val key = dataStreamKey(session, stream, DATASTREAM_INPUT_KEY) ?: return null
        val formatBits = (stream["audioFormat"] as? Number)?.toLong() ?: 0L
        val framesPerPacket = (stream["framesPerPacket"] as? Number)?.toInt() ?: 0
        val frameMillis = if (format.codec == AudioCodecKind.OPUS) {
            20
        } else if (framesPerPacket > 0) {
            Math.round(framesPerPacket * 1000.0 / format.sampleRate).toInt().coerceIn(5, 60)
        } else {
            20
        }
        val opusBitrate = when {
            formatBits and OPUS_48K != 0L -> 96_000
            formatBits and OPUS_24K != 0L -> 64_000
            else -> 48_000
        }
        return MicrophoneConfig(
            audioType = format.audioType,
            sampleRate = format.sampleRate,
            channels = format.channels,
            payloadType = type,
            frameMillis = frameMillis,
            host = host,
            port = port,
            key = key,
            codec = format.codec,
            bitrate = if (format.codec == AudioCodecKind.OPUS) opusBitrate else null,
            opusClockRate = MicrophoneConfig.opusClockRate(formatBits),
        )
    }

    private fun dataStreamKey(
        session: AirPlaySession,
        stream: Map<String, Any?>,
        label: String,
    ): ByteArray? {
        val shared = session.sharedSecret ?: return null
        val connectionId = unsignedPlistDecimal(stream["streamConnectionID"]) ?: return null
        return AirPlayCrypto.hkdfSha512(
            shared,
            "DataStream-Salt$connectionId".toByteArray(Charsets.US_ASCII),
            label.toByteArray(Charsets.US_ASCII),
            32,
        )
    }

    private fun isScreenStreamType(type: Int): Boolean =
        type == STREAM_TYPE_MAIN_SCREEN || type == STREAM_TYPE_ALT_SCREEN

    internal companion object {
        /**
         * Calls and Siri always record. App audio ("default", e.g. a WhatsApp voice note) also carries
         * guidance prompts, so it records only when the iPhone asks for input: an explicit `input` flag,
         * or, without one, the uplink port the iPhone sends for a recording stream.
         */
        fun wantsMicrophone(audioType: String, stream: Map<String, Any?>): Boolean = when (audioType) {
            "telephony", "speechrecognition" -> true
            "default", "compatibility" -> when (val input = stream["input"]) {
                is Boolean -> input
                is Number -> input.toInt() != 0
                else -> (stream["dataPort"] as? Number)?.toInt()?.let { it in 1..65535 } == true
            }
            else -> false
        }

        private const val TAG = "xcertplay-usb"
        private const val MICROPHONE_SCHEDULER_IDLE_SECONDS = 5L
        private const val STREAM_TYPE_MAIN_SCREEN = 110
        private const val STREAM_TYPE_ALT_SCREEN = 111
        private const val STREAM_TYPE_MAIN_AUDIO = 100
        private const val STREAM_TYPE_DATA = 130
        private const val DATASTREAM_OUTPUT_KEY = "DataStream-Output-Encryption-Key"
        private const val DATASTREAM_INPUT_KEY = "DataStream-Input-Encryption-Key"
        private const val IAP_DATASTREAM_UUID = "E9459FD0-BCAD-4C45-820F-1E72447EF2F2"
        private const val VIDEO_SETTINGS_STREAM_ID = 2L
        private const val FIRST_REMOTE_CONTROL_STREAM_ID = 3L
        private const val OPUS_24K = 0x20000000L
        private const val OPUS_48K = 0x40000000L
    }
}

internal fun unsignedPlistDecimal(value: Any?): String? = when (value) {
    is Long -> java.lang.Long.toUnsignedString(value)
    is Int -> Integer.toUnsignedString(value)
    is Short -> (value.toInt() and 0xffff).toString()
    is Byte -> (value.toInt() and 0xff).toString()
    is BigInteger -> if (value.signum() >= 0) value.toString() else null
    else -> (value as? Number)?.toLong()?.let(java.lang.Long::toUnsignedString)
}

internal fun unsignedPlistInteger(value: Any?): Any = when (value) {
    is Long -> if (value < 0) BigInteger(java.lang.Long.toUnsignedString(value)) else value
    is Int -> if (value < 0) BigInteger(Integer.toUnsignedString(value)) else value
    else -> value ?: 0L
}
