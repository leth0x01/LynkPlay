package com.shilapi.xcertplay.airplay

import org.junit.Assert.*
import org.junit.Test

class AirPlayReceiveBudgetTest {
    @Test fun channelLimitsAndAbsolutePartialDeadlines() {
        val control = RtspMessage.ReceiveBudget()
        val event = RtspMessage.ReceiveBudget()
        val partial = "POST / RTSP/1.0\r\nContent-Length: 100\r\n\r\na".toByteArray()
        control.update(partial, false, 1)
        event.update(ByteArray(0), true, 1)
        control.update(partial + byteArrayOf(1), false, 20_000_000_001)
        assertFalse(control.expired(29_000_000_001))
        assertTrue(control.expired(30_000_000_001))
        assertTrue(event.expired(15_000_000_001))
        control.update(ByteArray(0), false, 31_000_000_001)
        assertFalse(control.expired(Long.MAX_VALUE))
        val header = RtspMessage.ReceiveBudget()
        header.update("POST".toByteArray(), false, 1)
        header.update("POST /".toByteArray(), false, 14_000_000_001)
        assertTrue(header.expired(15_000_000_001))
        assertEquals(1152 * 1024, control.append(ByteArray(1152 * 1024 - 1), byteArrayOf(0)).size)
        try { control.append(ByteArray(1152 * 1024), byteArrayOf(0)); fail() } catch (_: IllegalArgumentException) { }
        try { control.appendEncrypted(ByteArray(81937), byteArrayOf(0)); fail() } catch (_: IllegalArgumentException) { }
    }

    @Test fun encryptedFragmentationAndEventResponseRemainCompatible() {
        val key = ByteArray(32) { it.toByte() }
        val writer = ControlCipher(key, key)
        val reader = ControlCipher(key, key)
        val wire = writer.encrypt("HTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\ntest".toByteArray())
        var encrypted = ByteArray(0)
        var plain = ByteArray(0)
        val budget = RtspMessage.ReceiveBudget()
        for (byte in wire) {
            encrypted = budget.appendEncrypted(encrypted, byteArrayOf(byte))
            val decoded = reader.decrypt(encrypted)
            encrypted = decoded.rest
            plain = budget.append(plain, decoded.data)
        }
        assertTrue(encrypted.isEmpty())
        val message = RtspMessage.parseMessages(plain, maxMessages = 1).messages.single()
        assertEquals("HTTP/1.1", message.method)
        assertArrayEquals("test".toByteArray(), message.body)
    }
}
