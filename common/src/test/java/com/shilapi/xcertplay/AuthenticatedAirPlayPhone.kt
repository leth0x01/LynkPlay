package com.shilapi.xcertplay

import com.shilapi.xcertplay.airplay.*
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*

/** Common-module business fixture: authenticate over public RTSP APIs, never inject pairing state. */
internal class AuthenticatedAirPlayPhone(
    config: AirPlayConfig,
    media: AirPlayMediaHandler,
) : AutoCloseable {
    private val controlThread = AtomicReference<Thread?>()
    private val peer: Socket
    val session: AirPlaySession

    init {
        val address = InetAddress.getByName("127.0.0.1")
        val server = ServerSocket(0, 1, address)
        peer = try {
            Socket(address, server.localPort).apply { soTimeout = 3000 }
        } catch (error: Exception) {
            server.close()
            throw error
        }
        val accepted = try {
            server.accept()
        } catch (error: Exception) {
            peer.close()
            server.close()
            throw error
        }
        server.close()
        val identity = AirPlayIdentity.generate()
        val controller = AirPlayCrypto.ed25519Generate()
        val identifier = "common-test-controller".toByteArray(Charsets.UTF_8)
        val pairings = PairingStore().apply { save(String(identifier, Charsets.UTF_8), controller.publicKey) }
        session = AirPlaySession(accepted, config, identity, pairings, null,
            object : AirPlaySessionListener {
                override fun onDebugLog(message: String) {
                    if (Thread.currentThread().name == "airplay-control") {
                        controlThread.compareAndSet(null, Thread.currentThread())
                    }
                }
            }, media)
        var ready = false
        try {
            session.start()
            val ephemeral = AirPlayCrypto.x25519Generate()
            write(request("POST", "/pair-verify", Tlv8Codec.encode(listOf(
                Tlv8Item(6, byteArrayOf(1)), Tlv8Item(3, ephemeral.publicKey),
            ))))
            val m2 = Tlv8Codec.decode(readPlain().body)
            assertArrayEquals(byteArrayOf(2), m2[6])
            assertNull(m2[7])
            val accessoryEphemeral = m2[3]!!
            val shared = AirPlayCrypto.x25519Shared(ephemeral.privateKey, accessoryEphemeral)
            fun key(salt: String, info: String) = AirPlayCrypto.hkdfSha512(shared,
                salt.toByteArray(Charsets.US_ASCII), info.toByteArray(Charsets.US_ASCII))
            val verifyKey = key("Pair-Verify-Encrypt-Salt", "Pair-Verify-Encrypt-Info")
            val sub = Tlv8Codec.decode(AirPlayCrypto.chachaOpen(verifyKey,
                AirPlayCrypto.nonceLabel("PV-Msg02"), m2[5]!!))
            assertTrue(AirPlayCrypto.ed25519Verify(identity.publicKey,
                accessoryEphemeral + sub[1]!! + ephemeral.publicKey, sub[10]!!))
            val signature = AirPlayCrypto.ed25519Sign(controller.privateKey,
                ephemeral.publicKey + identifier + accessoryEphemeral)
            val sealed = AirPlayCrypto.chachaSeal(verifyKey, AirPlayCrypto.nonceLabel("PV-Msg03"),
                Tlv8Codec.encode(listOf(Tlv8Item(1, identifier), Tlv8Item(10, signature))))
            write(request("POST", "/pair-verify", Tlv8Codec.encode(listOf(
                Tlv8Item(6, byteArrayOf(3)), Tlv8Item(5, sealed),
            ))))
            val m4 = Tlv8Codec.decode(readPlain().body) // M4 itself must still be plaintext.
            assertArrayEquals(byteArrayOf(4), m4[6])
            assertNull(m4[7])

            // A real encrypted round trip proves cipher installation, not merely M3 verification.
            val cipher = ControlCipher(key("Control-Salt", "Control-Read-Encryption-Key"),
                key("Control-Salt", "Control-Write-Encryption-Key"))
            write(cipher.encrypt(request("OPTIONS", "*")))
            val input = peer.getInputStream()
            val header = readExactly(input, 2)
            val length = (header[0].toInt() and 255) or ((header[1].toInt() and 255) shl 8)
            val response = RtspMessage.parseMessages(cipher.decrypt(header + readExactly(input, length + 16)).data)
                .messages.single()
            assertEquals("200", response.path)
            assertTrue(session.isAuthenticated)
            assertEquals(String(identifier, Charsets.UTF_8), session.controllerId)
            assertArrayEquals(shared, session.sharedSecret)
            ready = true
        } finally {
            if (!ready) close()
        }
    }

    private fun request(method: String, path: String, body: ByteArray = ByteArray(0)): ByteArray =
        "$method $path RTSP/1.0\r\nCSeq: 1\r\nContent-Length: ${body.size}\r\n\r\n"
            .toByteArray(Charsets.US_ASCII) + body

    private fun write(bytes: ByteArray) { peer.getOutputStream().apply { write(bytes); flush() } }

    private fun readPlain(): RtspMessage.Request {
        val input = peer.getInputStream()
        val head = ByteArrayOutputStream()
        var tail = 0
        do {
            val byte = input.read()
            check(byte >= 0) { "EOF during pair-verify" }
            head.write(byte)
            tail = (tail shl 8) or byte
            check(head.size() <= 32 * 1024) { "Oversized pairing response" }
        } while (tail != 0x0d0a0d0a)
        val header = head.toByteArray()
        val length = String(header, Charsets.US_ASCII).lineSequence()
            .first { it.startsWith("Content-Length:", ignoreCase = true) }
            .substringAfter(':').trim().toInt()
        require(length in 0..1024 * 1024)
        return RtspMessage.parseMessages(header + readExactly(input, length)).messages.single()
    }

    private fun readExactly(input: InputStream, size: Int): ByteArray = ByteArray(size).also { bytes ->
        var offset = 0
        while (offset < size) {
            val count = input.read(bytes, offset, size - offset)
            check(count > 0) { "EOF during control response" }
            offset += count
        }
    }

    override fun close() {
        try { session.close() } finally {
            peer.close()
            controlThread.get()?.takeIf { it !== Thread.currentThread() }?.let { thread ->
                thread.join(TimeUnit.SECONDS.toMillis(3))
                check(!thread.isAlive) { "Authenticated fixture leaked its control thread" }
            }
        }
    }
}
