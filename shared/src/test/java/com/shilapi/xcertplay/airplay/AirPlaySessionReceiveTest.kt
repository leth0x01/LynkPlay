package com.shilapi.xcertplay.airplay

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AirPlaySessionReceiveTest {
    private fun session(socket: Socket, ended: AtomicInteger): AirPlaySession = AirPlaySession(
        socket, AirPlayConfig(deviceName = "test", deviceId = "02:00:00:00:00:02", btMac = "02:00:00:00:00:01",
            sourceVersion = "1.0", main = AirPlayDisplayConfig(widthPixels = 800, heightPixels = 480)),
        AirPlayIdentity.generate(), PairingStore(), null,
        object : AirPlaySessionListener { override fun onSessionEnded(session: AirPlaySession) { ended.incrementAndGet() } },
        object : AirPlayMediaHandler {},
    )

    @Test fun receiveEntryClosesOnlyTheMalformedPeerAndCloseIsIdempotent() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            Socket(server.inetAddress, server.localPort).use { client ->
                val ended = AtomicInteger()
                val session = session(server.accept(), ended)
                session.start()
                try {
                    client.soTimeout = 3000
                    client.getOutputStream().write("POST /command RTSP/1.0\r\nContent-Length: 2147483648\r\n\r\n".toByteArray())
                    assertEquals(-1, runCatching { client.getInputStream().read() }.getOrDefault(-1))
                    session.close()
                    session.checkReceiveDeadline(System.nanoTime() + 61_000_000_000L)
                    val until = System.nanoTime() + 2_000_000_000L
                    while (ended.get() == 0 && System.nanoTime() < until) Thread.yield()
                    assertEquals(1, ended.get())
                } finally { session.close() }
            }
        }
    }

    @Test fun repeatedEventOpenReusesTheListenerAndCloseReleasesItsPort() {
        val ended = AtomicInteger()
        val session = session(Socket(), ended)
        val open = AirPlaySession::class.java.getDeclaredMethod("openEvent").apply { isAccessible = true }
        val first = open.invoke(session) as Int
        assertEquals(first, open.invoke(session))
        session.close()
        session.close()
        assertEquals(1, ended.get())
        ServerSocket(first, 1, InetAddress.getByName("::")).use { assertTrue(it.isBound) }
    }
}
