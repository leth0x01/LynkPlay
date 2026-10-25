package com.shilapi.xcertplay.airplay

import java.io.Closeable
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import org.junit.Assert.*

/** Real controller M1–M4, including the accessory M2 signature. No authentication field injection. */
internal class PairVerifyTestPeer(
    config: AirPlayConfig = authenticationTestConfig(),
    media: AirPlayMediaHandler = object : AirPlayMediaHandler {},
    listener: AirPlaySessionListener = object : AirPlaySessionListener {},
    closePeerWithSession: Boolean = false,
) : Closeable {
    val pairings = PairingStore()
    val controller = AirPlayCrypto.ed25519Generate()
    val identity = AirPlayIdentity.generate()
    val controllerId = "test-controller"
    private val ephemeral = AirPlayCrypto.x25519Generate()
    val peer: Socket
    val session: AirPlaySession
    lateinit var shared: ByteArray
        private set
    lateinit var control: ControlCipher
        private set
    private lateinit var accessoryEphemeral: ByteArray
    private lateinit var verifyKey: ByteArray

    init {
        val loopback = InetAddress.getByName("127.0.0.1")
        val server = ServerSocket(0, 1, loopback)
        peer = Socket(loopback, server.localPort).apply { soTimeout = 3000 }
        val accepted = server.accept()
        server.close()
        // The business tests retain only session; closing it also releases their controller endpoint.
        val transport = object : Socket() {
            override fun getInputStream() = accepted.getInputStream()
            override fun getOutputStream() = accepted.getOutputStream()
            override fun getInetAddress() = accepted.inetAddress
            override fun getLocalAddress() = accepted.localAddress
            override fun getRemoteSocketAddress() = accepted.remoteSocketAddress
            override fun setKeepAlive(value: Boolean) { accepted.keepAlive = value }
            override fun setTcpNoDelay(value: Boolean) { accepted.tcpNoDelay = value }
            override fun close() { accepted.close(); if (closePeerWithSession) peer.close() }
        }
        pairings.save(controllerId, controller.publicKey)
        session = AirPlaySession(transport, config, identity, pairings, null, listener, media)
        session.start()
    }

    fun begin() {
        write(request("POST", "/pair-verify", Tlv8Codec.encode(listOf(
            Tlv8Item(6, byteArrayOf(1)), Tlv8Item(3, ephemeral.publicKey),
        ))))
        val m2 = Tlv8Codec.decode(readPlain().body)
        assertArrayEquals(byteArrayOf(2), m2[6])
        accessoryEphemeral = m2[3]!!
        shared = AirPlayCrypto.x25519Shared(ephemeral.privateKey, accessoryEphemeral)
        verifyKey = key("Pair-Verify-Encrypt-Salt", "Pair-Verify-Encrypt-Info")
        val sub = Tlv8Codec.decode(AirPlayCrypto.chachaOpen(verifyKey, AirPlayCrypto.nonceLabel("PV-Msg02"), m2[5]!!))
        assertTrue(AirPlayCrypto.ed25519Verify(identity.publicKey,
            concatBytes(accessoryEphemeral, sub[1]!!, ephemeral.publicKey), sub[10]!!))
        control = ControlCipher(key("Control-Salt", "Control-Read-Encryption-Key"),
            key("Control-Salt", "Control-Write-Encryption-Key"))
    }

    fun m3(validSignature: Boolean = true, id: String = controllerId): ByteArray {
        val identifier = id.toByteArray()
        val signature = AirPlayCrypto.ed25519Sign(controller.privateKey,
            concatBytes(ephemeral.publicKey, identifier, accessoryEphemeral))
        if (!validSignature) signature[0] = (signature[0].toInt() xor 1).toByte()
        val sealed = AirPlayCrypto.chachaSeal(verifyKey, AirPlayCrypto.nonceLabel("PV-Msg03"),
            Tlv8Codec.encode(listOf(Tlv8Item(1, identifier), Tlv8Item(10, signature))))
        return request("POST", "/pair-verify", Tlv8Codec.encode(listOf(
            Tlv8Item(6, byteArrayOf(3)), Tlv8Item(5, sealed),
        )))
    }

    fun authenticate() {
        begin()
        write(m3())
        assertM4()
        await { session.isAuthenticated }
        assertArrayEquals(shared, session.sharedSecret)
        assertEquals(controllerId, session.controllerId)
    }

    fun assertM4() {
        val m4 = readPlain() // Deliberately NOT decrypted: M4 must be flushed as plaintext.
        assertArrayEquals(byteArrayOf(4), Tlv8Codec.decode(m4.body)[6])
        assertNull(Tlv8Codec.decode(m4.body)[7])
    }

    fun key(salt: String, info: String) = AirPlayCrypto.hkdfSha512(shared, salt.asciiBytes(), info.asciiBytes())
    fun write(bytes: ByteArray) { peer.getOutputStream().apply { write(bytes); flush() } }
    fun readPlain(): RtspMessage.Request = readPlainMessage(peer.getInputStream())
    fun readEncrypted(socket: Socket = peer, cipher: ControlCipher = control): RtspMessage.Request {
        val input = socket.getInputStream()
        val lo = input.read(); val hi = input.read()
        check(lo >= 0 && hi >= 0) { "EOF before encrypted response" }
        val frame = byteArrayOf(lo.toByte(), hi.toByte()) + readExactly(input, lo + (hi shl 8) + 16)
        return RtspMessage.parseMessages(cipher.decrypt(frame).data).messages.single()
    }
    override fun close() { session.close(); peer.close() }
}

internal fun authenticationTestConfig() = AirPlayConfig(
    deviceName = "test", deviceId = "02:00:00:00:00:02", btMac = "02:00:00:00:00:01",
    sourceVersion = "1", main = AirPlayDisplayConfig(widthPixels = 800, heightPixels = 480),
)

internal fun authenticatedTestSession(
    config: AirPlayConfig,
    media: AirPlayMediaHandler = object : AirPlayMediaHandler {},
    listener: AirPlaySessionListener = object : AirPlaySessionListener {},
): AirPlaySession = PairVerifyTestPeer(config, media, listener, closePeerWithSession = true).let { fixture ->
    try { fixture.authenticate(); fixture.session } catch (error: Exception) { fixture.close(); throw error }
}

internal fun request(method: String, path: String, body: ByteArray = ByteArray(0)): ByteArray =
    "$method $path RTSP/1.0\r\nCSeq: 1\r\nContent-Length: ${body.size}\r\n\r\n".asciiBytes() + body

internal fun readPlainMessage(input: InputStream): RtspMessage.Request {
    val head = java.io.ByteArrayOutputStream()
    while (!head.toByteArray().takeLast(4).toByteArray().contentEquals("\r\n\r\n".asciiBytes())) {
        val next = input.read(); check(next >= 0) { "EOF before response" }; head.write(next)
        check(head.size() <= 32768)
    }
    val header = head.toByteArray()
    val length = String(header, Charsets.US_ASCII).lineSequence()
        .first { it.startsWith("Content-Length:", ignoreCase = true) }.substringAfter(':').trim().toInt()
    return RtspMessage.parseMessages(header + readExactly(input, length)).messages.single()
}

private fun readExactly(input: InputStream, size: Int): ByteArray = ByteArray(size).also { bytes ->
    var offset = 0
    while (offset < size) { val n = input.read(bytes, offset, size - offset); check(n > 0); offset += n }
}

internal fun await(condition: () -> Boolean) {
    val end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3)
    var completed = condition()
    while (!completed && System.nanoTime() < end) {
        Thread.sleep(2)
        completed = condition()
    }
    assertTrue("condition did not complete", completed)
}
