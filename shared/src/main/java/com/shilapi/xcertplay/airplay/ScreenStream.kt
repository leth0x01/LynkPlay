package com.shilapi.xcertplay.airplay

import android.util.Log
import java.io.Closeable
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean

enum class VideoCodec { H264, H265 }

/**
 * Receives one CarPlay screen stream on a TCP data port.
 *
 * Each message is a 128-byte AirPlayScreenHeader followed by a body: a clear VideoConfig
 * (avcC/hvcC) or a ChaCha20-Poly1305 sealed VideoFrame. The key is the DataStream output key
 * and the per-frame nonce is an 8-byte little-endian counter. Matching peers are bounded candidates
 * until their first frame authenticates; clear configuration is retained, never delivered before it.
 */
class ScreenStream(
    private val key: ByteArray,
    private val onDiagnostic: (String) -> Unit = {},
    private val bindAddress: InetAddress? = null,
    private val expectedPeer: InetAddress? = null,
    private val authenticationTimeoutMillis: Int = 5_000,
) : Closeable {
    interface Listener {
        fun onCodec(codec: VideoCodec) {}
        fun onConfig(codecData: ByteArray) {}
        fun onFrame(naluBytes: ByteArray) {}
        /**
         * A frame with the iPhone's frame time ([senderNanos], from the header) and when its body finished
         * arriving ([arrivalNanos], System.nanoTime). Listeners that do not pace frames ignore both.
         */
        fun onFrame(naluBytes: ByteArray, senderNanos: Long, arrivalNanos: Long) = onFrame(naluBytes)
        fun onClosed(cause: Throwable?) {}
    }

    internal var beforePromotion: (() -> Unit)? = null
    private val closed = AtomicBoolean(false)
    private val firstFrameLogged = AtomicBoolean(false)
    private val lock = Any()
    // Socket admission, retained bytes and ownership are guarded by lock. Counters are per reader.
    private val candidates = mutableSetOf<Candidate>()
    private var pendingBytes = 0
    private var owner: Candidate? = null
    private var server: ServerSocket? = null
    private var thread: Thread? = null
    @Volatile private var listener: Listener = object : Listener {}

    private class Candidate(val socket: Socket, timeoutMillis: Int) {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
        var reserved = 0
        var received = 0L
        var configBytes = 0
        val configs = mutableListOf<ByteArray>()
        var thread: Thread? = null
    }

    fun listen(listener: Listener): Int = synchronized(lock) {
        require(bindAddress != null && !bindAddress.isAnyLocalAddress) { "Screen requires a concrete control local address" }
        require(expectedPeer != null && !expectedPeer.isAnyLocalAddress) { "Screen requires a control peer" }
        require(authenticationTimeoutMillis > 0)
        check(!closed.get() && server == null)
        this.listener = listener
        val bound = ServerSocket()
        try {
            bound.reuseAddress = true
            bound.bind(InetSocketAddress(bindAddress, 0))
            server = bound
            thread = Thread({ accept(bound) }, "airplay-screen").apply { isDaemon = true; start() }
            bound.localPort
        } catch (error: Exception) {
            safeClose(bound)
            throw error
        }
    }

    override fun close() {
        synchronized(lock) {
            if (!closed.compareAndSet(false, true)) return
            safeClose(server)
            candidates.forEach { safeClose(it.socket); it.thread?.interrupt() }
            thread?.interrupt()
        }
    }

    private fun accept(bound: ServerSocket) {
        try {
            while (!closed.get()) {
                val socket = bound.accept()
                synchronized(lock) {
                    if (closed.get() || owner != null || !samePeer(socket.inetAddress) || candidates.size >= MAX_CANDIDATES) {
                        safeClose(socket)
                    } else {
                        val candidate = Candidate(socket, authenticationTimeoutMillis)
                        candidates.add(candidate)
                        candidate.thread = Thread({ run(candidate) }, "airplay-screen-candidate").apply {
                            isDaemon = true
                            start()
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Closing the listener (including promotion) is not a control-session EOF.
        }
    }

    private fun samePeer(address: InetAddress): Boolean =
        address == expectedPeer &&
            // Some socket implementations omit the scope on accepted peers. The concrete local
            // bind still selects the interface; reject an explicit conflicting link-local scope.
            (expectedPeer !is java.net.Inet6Address || address !is java.net.Inet6Address ||
                !address.isLinkLocalAddress || expectedPeer.scopeId == 0 || address.scopeId == 0 ||
                expectedPeer.scopeId == address.scopeId)

    private fun reserve(candidate: Candidate, size: Int): Boolean = synchronized(lock) {
        if (closed.get() || (owner != null && owner !== candidate)) return false
        if (owner === candidate) return true
        candidate.received += HEADER_LEN.toLong() + size
        if (candidate.received > MAX_CANDIDATE_BYTES || size > MAX_PENDING_BYTES - pendingBytes) return false
        pendingBytes += size
        candidate.reserved += size
        true
    }

    private fun release(candidate: Candidate, size: Int) = synchronized(lock) {
        pendingBytes -= size
        candidate.reserved -= size
    }

    private fun promote(candidate: Candidate): Boolean = synchronized(lock) {
        if (closed.get() || owner != null || System.nanoTime() >= candidate.deadline) return false
        owner = candidate
        safeClose(server)
        candidates.filter { it !== candidate }.forEach { safeClose(it.socket) }
        candidate.socket.soTimeout = 0 // Paused authenticated video is not a failed handshake.
        true
    }

    private fun run(candidate: Candidate) {
        val sock = candidate.socket
        var counter = 0L // A failed candidate must never consume the legitimate phone's nonce 0.
        var authenticated = false
        var failure: Throwable? = null
        val stats = StreamReceiveStats("video", onDiagnostic)
        try {
            val input = sock.getInputStream()
            while (!closed.get()) {
                stats.reading()
                val header = readFully(input, HEADER_LEN, candidate, authenticated) ?: break
                val bodySize = readU32Le(header, 0)
                val opcode = header[OPCODE_OFFSET].toInt() and 0xff
                require(bodySize in 0..MAX_BODY) { "Invalid screen body length" }
                if (!authenticated && opcode == OP_VIDEO_CONFIG) {
                    require(bodySize <= MAX_CONFIG_BYTES - candidate.configBytes && candidate.configs.size < MAX_CONFIGS)
                }
                if (!reserve(candidate, bodySize)) break
                val body = readFully(input, bodySize, candidate, authenticated) ?: break
                val arrivalNanos = System.nanoTime()
                stats.received(HEADER_LEN + bodySize)
                when (opcode) {
                    OP_VIDEO_FRAME -> {
                        val start = System.nanoTime()
                        val payload = ScreenCodec.decryptFrame(key, counter, header, body)
                        stats.decrypted(System.nanoTime() - start, body.size)
                        counter++
                        if (!authenticated) {
                            beforePromotion?.invoke()
                            if (!promote(candidate)) break
                            authenticated = true
                        }
                        synchronized(lock) {
                            if (!closed.get()) {
                                candidate.configs.forEach(::deliverConfig)
                                candidate.configs.clear()
                                if (firstFrameLogged.compareAndSet(false, true)) {
                                    Log.i(TAG, "video first decrypted frame sealed=${body.size} plain=${payload.size} " +
                                        "head=${payload.hexPrefix(16)} chacha=${AirPlayCrypto.chachaImplementation}")
                                }
                                if (!closed.get()) listener.onFrame(
                                    ScreenCodec.lengthPrefixedToAnnexB(payload), ScreenCodec.senderNanos(header), arrivalNanos,
                                )
                            }
                        }
                        // Promotion releases all previously retained config/body storage from the budget.
                        if (candidate.reserved > 0) release(candidate, candidate.reserved)
                    }
                    OP_VIDEO_CONFIG -> {
                        if (authenticated) synchronized(lock) {
                            if (!closed.get()) deliverConfig(body)
                        } else {
                            candidate.configs.add(body)
                            candidate.configBytes += body.size
                        }
                    }
                    else -> if (!authenticated) release(candidate, bodySize)
                }
                stats.processed()
            }
        } catch (error: Exception) {
            failure = error
        } finally {
            safeClose(sock)
            val notify = synchronized(lock) {
                release(candidate, candidate.reserved)
                candidate.configs.clear()
                candidates.remove(candidate)
                // Only a proven owner's remote end can terminate the control session. Local close
                // and rejected candidates never emit onClosed, even if their reads fail late.
                if (owner === candidate && !closed.get()) {
                    close()
                    true
                } else false
            }
            stats.flush(ended = true)
            if (notify) listener.onClosed(failure)
        }
    }

    private fun deliverConfig(body: ByteArray) {
        val (codec, codecData) = ScreenCodec.detectConfig(body)
        Log.i(TAG, "video codec config codec=$codec body=${body.size} data=${codecData.size}")
        listener.onCodec(codec)
        if (!closed.get()) listener.onConfig(codecData)
    }

    private fun readFully(input: InputStream, length: Int, candidate: Candidate, authenticated: Boolean): ByteArray? {
        val output = ByteArray(length)
        var offset = 0
        while (offset < length && !closed.get()) {
            if (!authenticated) {
                val remaining = candidate.deadline - System.nanoTime()
                if (remaining <= 0) throw SocketTimeoutException("Screen authentication deadline")
                candidate.socket.soTimeout = ((remaining + 999_999) / 1_000_000).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            }
            val read = input.read(output, offset, length - offset)
            if (read < 0) return null
            offset += read
        }
        return if (offset == length) output else null
    }

    private companion object {
        const val TAG = "xcertplay-usb"
        const val HEADER_LEN = 128
        const val OPCODE_OFFSET = 4
        const val OP_VIDEO_FRAME = 0
        const val OP_VIDEO_CONFIG = 1
        const val MAX_BODY = 8 * 1024 * 1024
        const val MAX_CANDIDATES = 4
        const val MAX_CONFIG_BYTES = 256 * 1024
        const val MAX_CONFIGS = 8
        const val MAX_CANDIDATE_BYTES = MAX_BODY + MAX_CONFIG_BYTES + HEADER_LEN * (MAX_CONFIGS + 1)
        const val MAX_PENDING_BYTES = 16 * 1024 * 1024
    }
}

private fun ByteArray.hexPrefix(length: Int): String =
    take(length).joinToString("") { "%02x".format(it.toInt() and 0xff) }

/** Extracts the avcC/hvcC codec-data record from a VideoConfig payload. */
object ScreenCodec {
    /**
     * The frame time in a screen header: bytes 8..15, a little-endian NTP 32.32 value, in nanoseconds.
     * On a Tang with iOS 27 consecutive main-screen frames are exactly 1/60 s apart (1/30 s on the
     * cluster stream), and skipped frames leave whole multiples.
     */
    fun senderNanos(header: ByteArray): Long {
        if (header.size < SENDER_TIME_OFFSET + 8) return 0L
        var raw = 0L
        for (index in 7 downTo 0) raw = (raw shl 8) or (header[SENDER_TIME_OFFSET + index].toLong() and 0xff)
        return (raw ushr 32) * 1_000_000_000L + ((raw and 0xffff_ffffL) * 1_000_000_000L ushr 32)
    }

    private const val SENDER_TIME_OFFSET = 8

    fun decryptFrame(key: ByteArray, counter: Long, header: ByteArray, body: ByteArray): ByteArray {
        require(body.size >= TAG_SIZE) { "Video frame is missing its authentication tag" }
        return AirPlayCrypto.chachaOpen(key, AirPlayCrypto.nonce64(counter), body, header)
    }

    /**
     * Replaces each four-byte NAL length with an Annex B start code in place.
     *
     * The payload is left untouched unless every length-prefixed NAL is valid, so malformed
     * input keeps its original bytes for the normal decoder error path.
     */
    fun lengthPrefixedToAnnexB(payload: ByteArray): ByteArray {
        if (payload.size < 4 || payload.startsWithStartCode()) return payload

        var offset = 0
        while (offset + 4 <= payload.size) {
            val length = readU32Be(payload, offset)
            offset += 4
            if (length <= 0 || offset + length > payload.size) return payload
            offset += length
        }
        if (offset != payload.size) return payload

        offset = 0
        while (offset + 4 <= payload.size) {
            val length = readU32Be(payload, offset)
            payload[offset] = 0
            payload[offset + 1] = 0
            payload[offset + 2] = 0
            payload[offset + 3] = 1
            offset += 4 + length
        }
        return payload
    }

    fun detectConfig(payload: ByteArray): Pair<VideoCodec, ByteArray> {
        for (index in 4..payload.size - 4) {
            val fourcc = String(payload, index, 4, Charsets.US_ASCII)
            when (fourcc) {
                "hvcC" -> return VideoCodec.H265 to payload.copyOfRange(index + 4, payload.size)
                "avcC" -> return VideoCodec.H264 to payload.copyOfRange(index + 4, payload.size)
            }
        }
        return if (looksLikeAvcC(payload)) VideoCodec.H264 to payload else VideoCodec.H265 to payload
    }

    private fun looksLikeAvcC(payload: ByteArray): Boolean {
        if (payload.size < 9) return false
        if ((payload[5].toInt() and 0x1f) < 1) return false
        val spsLength = readU16Be(payload, 6)
        if (8 + spsLength > payload.size) return false
        return (payload[8].toInt() and 0x1f) == 7
    }

    private fun readU16Be(source: ByteArray, offset: Int): Int =
        ((source[offset].toInt() and 0xff) shl 8) or (source[offset + 1].toInt() and 0xff)

    const val TAG_SIZE = 16
}

private fun ByteArray.startsWithStartCode(): Boolean =
    size >= 4 &&
        this[0] == 0.toByte() &&
        this[1] == 0.toByte() &&
        this[2] == 0.toByte() &&
        this[3] == 1.toByte()

private fun readU32Be(source: ByteArray, offset: Int): Int =
    ((source[offset].toInt() and 0xff) shl 24) or
        ((source[offset + 1].toInt() and 0xff) shl 16) or
        ((source[offset + 2].toInt() and 0xff) shl 8) or
        (source[offset + 3].toInt() and 0xff)

private fun readU32Le(source: ByteArray, offset: Int): Int =
    (source[offset].toInt() and 0xff) or
        ((source[offset + 1].toInt() and 0xff) shl 8) or
        ((source[offset + 2].toInt() and 0xff) shl 16) or
        ((source[offset + 3].toInt() and 0xff) shl 24)
