package com.shilapi.xcertplay.airplay

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledThreadPoolExecutor
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class ScreenStreamAdmissionTest {
    private val key = ByteArray(32) { it.toByte() }
    private val ipv4 = InetAddress.getByName("127.0.0.1")
    private val events = LinkedBlockingQueue<String>()
    private val listener = object : ScreenStream.Listener {
        override fun onCodec(codec: VideoCodec) { events.add("codec") }
        override fun onConfig(codecData: ByteArray) { events.add("config:${codecData.toList()}") }
        override fun onFrame(naluBytes: ByteArray) { events.add("frame:${naluBytes.toList()}") }
        override fun onClosed(cause: Throwable?) { events.add("closed") }
    }

    @Test fun silentSameIpCandidateDoesNotBlockAuthenticatedSecondConnection() {
        ScreenStream(key, bindAddress = ipv4, expectedPeer = ipv4).use { stream ->
            val port = stream.listen(listener)
            connect(ipv4, port).use { silent ->
                // A completely silent first socket must not serialize admission of the phone.
                awaitState(stream) { count, _ -> count == 1 }
                assertNull(events.poll(100, TimeUnit.MILLISECONDS))
                connect(ipv4, port).use { good ->
                    good.getOutputStream().write(message(1, byteArrayOf(3, 4)))
                    assertNull(events.poll(100, TimeUnit.MILLISECONDS))
                    good.getOutputStream().write(frame(0, byteArrayOf(9)))
                    assertEquals("codec", next())
                    assertEquals("config:[3, 4]", next())
                    assertEquals("frame:[9]", next())
                    good.getOutputStream().write(frame(1, byteArrayOf(10)))
                    assertEquals("frame:[10]", next())
                    assertPeerClosed(silent)
                }
                assertEquals("closed", next()) // Only an authenticated owner's EOF ends the stream.
            }
        }
    }

    @Test fun badTagShortFrameEofAndMalformedLengthsDoNotOwnOrAdvanceNonce() {
        ScreenStream(key, bindAddress = ipv4, expectedPeer = ipv4).use { stream ->
            val port = stream.listen(listener)
            val invalid = listOf(
                frame(0, byteArrayOf(8)).also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() },
                frame(1, byteArrayOf(8)), // A new socket must authenticate at nonce 0, not skip ahead.
                message(0, byteArrayOf(1)),
                header(0, -1),
                header(0, 8 * 1024 * 1024 + 1),
            )
            for (wire in invalid) connect(ipv4, port).use { bad ->
                bad.getOutputStream().write(message(1, byteArrayOf(5)) + wire)
                assertPeerClosed(bad)
            }
            connect(ipv4, port).close() // Unauthenticated EOF must not end the listener.
            assertNull(events.poll(100, TimeUnit.MILLISECONDS))
            connect(ipv4, port).use { good ->
                // Fragmented header followed by coalesced messages still preserves config -> frame.
                val wire = message(1, byteArrayOf(6)) + frame(0, byteArrayOf(7)) + frame(1, byteArrayOf(8))
                good.getOutputStream().write(wire, 0, 17)
                good.getOutputStream().write(wire, 17, wire.size - 17)
                assertEquals("codec", next())
                assertEquals("config:[6]", next())
                assertEquals("frame:[7]", next())
                assertEquals("frame:[8]", next())
            }
        }
    }

    @Test fun wrongPeerIsRejectedButListenerSurvives() {
        ScreenStream(key, bindAddress = ipv4, expectedPeer = ipv4).use { stream ->
            val port = stream.listen(listener)
            Socket().use { stranger ->
                stranger.bind(InetSocketAddress(InetAddress.getByName("127.0.0.2"), 0))
                stranger.connect(InetSocketAddress(ipv4, port))
                assertPeerClosed(stranger)
            }
            assertNull(events.poll(100, TimeUnit.MILLISECONDS))
            connect(ipv4, port).use { good ->
                good.getOutputStream().write(frame(0, byteArrayOf(1)))
                assertEquals("frame:[1]", next())
            }
        }
    }

    @Test fun absoluteDeadlineAndConfigBudgetReclaimCandidates() {
        val validFrame = frame(0, byteArrayOf(2)) // Do not charge crypto class initialization to admission.
        ScreenStream(key, bindAddress = ipv4, expectedPeer = ipv4, authenticationTimeoutMillis = 500).use { stream ->
            val port = stream.listen(listener)
            connect(ipv4, port).use { slow ->
                slow.getOutputStream().write(header(1, 1024) + byteArrayOf(1))
                val trickle = ScheduledThreadPoolExecutor(1) { task ->
                    Thread(task, "screen-test-trickle").apply { isDaemon = true }
                }
                try {
                    trickle.scheduleWithFixedDelay({
                        // A per-read idle timeout would be renewed indefinitely by these bytes.
                        try { slow.getOutputStream().write(1) } catch (_: java.io.IOException) { }
                    }, 20, 20, TimeUnit.MILLISECONDS)
                    assertPeerClosed(slow)
                } finally {
                    trickle.shutdownNow()
                    assertTrue(trickle.awaitTermination(3, TimeUnit.SECONDS))
                }
            }
            connect(ipv4, port).use { large ->
                large.getOutputStream().write(header(1, 256 * 1024 + 1))
                assertPeerClosed(large) // Rejected before allocating/reading the declared body.
            }
            assertNull(events.poll(50, TimeUnit.MILLISECONDS))
            connect(ipv4, port).use { good ->
                good.getOutputStream().write(validFrame)
                assertEquals("frame:[2]", next())
            }
        }
    }

    @Test fun closeReclaimsAllCandidatesAndDoesNotNotifySession() {
        val stream = ScreenStream(key, bindAddress = ipv4, expectedPeer = ipv4)
        val port = stream.listen(listener)
        val sockets = (1..4).map { connect(ipv4, port) }
        try {
            awaitState(stream) { count, _ -> count == 4 }
            val lock = ScreenStream::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(stream)
            val candidates = ScreenStream::class.java.getDeclaredField("candidates").apply { isAccessible = true }
            val readers = synchronized(lock) {
                (candidates.get(stream) as Set<*>).map { candidate ->
                    candidate!!.javaClass.getDeclaredField("thread").apply { isAccessible = true }.get(candidate) as Thread
                }
            }
            stream.close()
            stream.close()
            sockets.forEach(::assertPeerClosed)
            readers.forEach { it.join(3000); assertFalse(it.isAlive) }
            awaitState(stream) { count, bytes -> count == 0 && bytes == 0 }
            val acceptThread = ScreenStream::class.java.getDeclaredField("thread").apply { isAccessible = true }
                .get(stream) as Thread
            acceptThread.join(3000)
            assertFalse(acceptThread.isAlive)
            assertNull(events.poll(100, TimeUnit.MILLISECONDS))
        } finally {
            sockets.forEach { it.close() }
            stream.close()
        }
    }

    @Test fun authenticatedVideoPauseDoesNotReuseAdmissionDeadline() {
        val first = frame(0, byteArrayOf(12))
        val second = frame(1, byteArrayOf(13))
        ScreenStream(key, bindAddress = ipv4, expectedPeer = ipv4, authenticationTimeoutMillis = 500).use { stream ->
            connect(ipv4, stream.listen(listener)).use { owner ->
                owner.getOutputStream().write(first)
                assertEquals("frame:[12]", next())
                assertNull(events.poll(750, TimeUnit.MILLISECONDS))
                owner.getOutputStream().write(second)
                assertEquals("frame:[13]", next())
            }
        }
    }

    @Test fun localCloseOfAuthenticatedOwnerDoesNotNotifySession() {
        val stream = ScreenStream(key, bindAddress = ipv4, expectedPeer = ipv4)
        try {
            connect(ipv4, stream.listen(listener)).use { owner ->
                owner.getOutputStream().write(frame(0, byteArrayOf(11)))
                assertEquals("frame:[11]", next())
                stream.close()
                assertPeerClosed(owner)
                awaitState(stream) { count, bytes -> count == 0 && bytes == 0 }
                assertNull(events.poll(100, TimeUnit.MILLISECONDS))
            }
        } finally {
            stream.close()
        }
    }

    @Test fun candidateCountAndTotalByteBudgetAreBoundedAndReturned() {
        ScreenStream(key, bindAddress = ipv4, expectedPeer = ipv4).use { stream ->
            val port = stream.listen(listener)
            val sockets = (1..4).map { connect(ipv4, port) }
            try {
                awaitState(stream) { count, _ -> count == 4 }
                connect(ipv4, port).use(::assertPeerClosed)
                sockets.take(2).forEach { it.getOutputStream().write(header(0, 8 * 1024 * 1024)) }
                awaitState(stream) { _, bytes -> bytes == 16 * 1024 * 1024 }
                sockets[2].getOutputStream().write(header(0, ScreenCodec.TAG_SIZE))
                assertPeerClosed(sockets[2])
                sockets.take(2).forEach { it.close() }
                awaitState(stream) { count, bytes -> count == 1 && bytes == 0 }
                sockets[3].getOutputStream().write(frame(0, byteArrayOf(4)))
                assertEquals("frame:[4]", next())
            } finally {
                sockets.forEach { it.close() }
            }
        }
    }

    @Test fun configCountIsBoundedWithoutAnyPrematureDelivery() {
        ScreenStream(key, bindAddress = ipv4, expectedPeer = ipv4).use { stream ->
            val port = stream.listen(listener)
            connect(ipv4, port).use { bad ->
                repeat(9) { bad.getOutputStream().write(message(1, byteArrayOf(5))) }
                assertPeerClosed(bad)
            }
            assertNull(events.poll(100, TimeUnit.MILLISECONDS))
            connect(ipv4, port).use { good ->
                good.getOutputStream().write(frame(0, byteArrayOf(6)))
                assertEquals("frame:[6]", next())
            }
        }
    }

    @Test fun ipv6LoopbackUsesControlAddressFamily() {
        val ipv6 = InetAddress.getByName("::1")
        ScreenStream(key, bindAddress = ipv6, expectedPeer = ipv6).use { stream ->
            connect(ipv6, stream.listen(listener)).use { good ->
                good.getOutputStream().write(frame(0, byteArrayOf(3)))
                assertEquals("frame:[3]", next())
            }
        }
    }

    @Test fun simultaneousAuthenticatedCandidatesHaveOneOwnerAndReturnAllBudget() {
        val firstWire = message(1, byteArrayOf(31)) + frame(0, byteArrayOf(41))
        val secondWire = message(1, byteArrayOf(32)) + frame(0, byteArrayOf(42))
        val authenticated = CountDownLatch(2)
        val release = CountDownLatch(1)
        ScreenStream(key, bindAddress = ipv4, expectedPeer = ipv4).use { stream ->
            stream.beforePromotion = {
                authenticated.countDown()
                check(release.await(3, TimeUnit.SECONDS))
            }
            val port = stream.listen(listener)
            connect(ipv4, port).use { first ->
                connect(ipv4, port).use { second ->
                    try {
                        first.getOutputStream().write(firstWire)
                        second.getOutputStream().write(secondWire)
                        assertTrue(authenticated.await(3, TimeUnit.SECONDS))
                        assertNull(events.poll()) // Both decrypted, neither has ownership yet.
                        release.countDown()
                        assertEquals("codec", next())
                        val config = next()
                        val winner = when (config) {
                            "config:[31]" -> { assertEquals("frame:[41]", next()); assertPeerClosed(second); first }
                            "config:[32]" -> { assertEquals("frame:[42]", next()); assertPeerClosed(first); second }
                            else -> error("Mixed/unknown candidate config: $config")
                        }
                        awaitState(stream) { count, bytes -> count == 1 && bytes == 0 }
                        assertNull(events.poll(100, TimeUnit.MILLISECONDS)) // Loser must not emit onClosed.
                        winner.getOutputStream().write(frame(1, byteArrayOf(43)))
                        assertEquals("frame:[43]", next())
                        stream.close()
                        awaitState(stream) { count, bytes -> count == 0 && bytes == 0 }
                        assertNull(events.poll(100, TimeUnit.MILLISECONDS))
                    } finally { release.countDown() }
                }
            }
        }
    }

    @Test fun missingOrWildcardEndpointsFailClosed() {
        for (address in listOf<InetAddress?>(null, InetAddress.getByName("0.0.0.0"))) {
            ScreenStream(key, bindAddress = address, expectedPeer = ipv4).use { stream ->
                try {
                    stream.listen(listener)
                    fail("Missing concrete control endpoint must not open a wildcard listener")
                } catch (_: IllegalArgumentException) { }
            }
        }
        ScreenStream(key, bindAddress = ipv4).use { stream ->
            try {
                stream.listen(listener)
                fail("A missing peer must not open a listener")
            } catch (_: IllegalArgumentException) { }
        }
    }

    private fun awaitState(stream: ScreenStream, condition: (Int, Int) -> Boolean) {
        val lock = ScreenStream::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(stream)
        val candidates = ScreenStream::class.java.getDeclaredField("candidates").apply { isAccessible = true }
        val bytes = ScreenStream::class.java.getDeclaredField("pendingBytes").apply { isAccessible = true }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (System.nanoTime() < deadline) {
            if (synchronized(lock) { condition((candidates.get(stream) as Set<*>).size, bytes.getInt(stream)) }) return
            Thread.yield()
        }
        fail("Screen candidate resources did not reach expected state")
    }

    private fun next(): String = events.poll(3, TimeUnit.SECONDS) ?: error("Missing video callback")
    private fun connect(host: InetAddress, port: Int) = Socket(host, port).apply { soTimeout = 3000 }
    private fun assertPeerClosed(socket: Socket) {
        socket.soTimeout = 3000
        try { assertEquals(-1, socket.getInputStream().read()) }
        catch (_: java.net.SocketException) { /* Reset is also a closed candidate. */ }
    }
    private fun header(op: Int, size: Int) = ByteArray(128).apply {
        for (i in 0..3) this[i] = (size ushr (8 * i)).toByte()
        this[4] = op.toByte()
    }
    private fun message(op: Int, body: ByteArray) = header(op, body.size) + body
    private fun frame(counter: Long, body: ByteArray): ByteArray {
        val header = header(0, body.size + ScreenCodec.TAG_SIZE)
        return header + AirPlayCrypto.chachaSeal(key, AirPlayCrypto.nonce64(counter), body, header)
    }
}
