package com.shilapi.xcertplay.network

import com.shilapi.xcertplay.airplay.*
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AirPlayAdmissionBudgetTest {
    @Test fun ninthPeerIsRejectedAcrossListenersAndExpiredSlotsCanBeReused() {
        val service = Robolectric.buildService(CarPlayVpnService::class.java).create().get()
        val peers = CopyOnWriteArrayList<AirPlaySession>()
        val ended = CopyOnWriteArrayList<AirPlaySession>()
        val sockets = mutableListOf<Socket>()
        val addresses = listOf(InetAddress.getByName("127.0.0.1"), InetAddress.getByName("127.0.0.2"))
        val result = service.attachWireless(addresses[0], AirPlayConfig(
            deviceName = "test", deviceId = "02:00:00:00:00:02", btMac = "02:00:00:00:00:01", sourceVersion = "1.0",
            main = AirPlayDisplayConfig(widthPixels = 800, heightPixels = 480), port = 0,
        ), AirPlayIdentity.generate(), PairingStore(), null, object : AirPlaySessionListener {
            override fun onSessionEnded(session: AirPlaySession) { ended.add(session) }
        }, object : AirPlayMediaHandler {
            override fun onSessionClosed(session: AirPlaySession) { peers.add(session) }
        }, additionalBindAddresses = listOf(addresses[1]))
        assertEquals(CarPlayVpnService.AttachResult.Started, result)
        try {
            repeat(8) { i ->
                sockets += Socket(addresses[i % 2], service.boundPort()!!).apply {
                    soTimeout = 3000
                    getOutputStream().write("OPTIONS * RTSP/1.0\r\nCSeq: 1\r\n\r\n".toByteArray())
                    val head = StringBuilder()
                    while (!head.endsWith("\r\n\r\n")) head.append(getInputStream().read().also { assertTrue(it >= 0) }.toChar())
                }
            }
            Socket(addresses[1], service.boundPort()!!).use { ninth ->
                ninth.soTimeout = 3000
                val read = runCatching { ninth.getInputStream().read() }.getOrDefault(-1)
                assertEquals(-1, read)
            }
            service.checkSessionDeadlines(System.nanoTime() + 61_000_000_000L)
            assertEquals(8, ended.size)
            assertEquals(8, peers.size)
            service.checkSessionDeadlines(System.nanoTime() + 62_000_000_000L)
            assertEquals(8, ended.size)
            Socket(addresses[0], service.boundPort()!!).use { replacement ->
                replacement.soTimeout = 3000
                replacement.getOutputStream().write("OPTIONS * RTSP/1.0\r\n\r\n".toByteArray())
                assertEquals('R'.code, replacement.getInputStream().read())
            }
        } finally {
            sockets.forEach { it.close() }
            service.onDestroy()
        }
    }
}
