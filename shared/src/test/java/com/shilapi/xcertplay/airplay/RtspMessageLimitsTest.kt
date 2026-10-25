package com.shilapi.xcertplay.airplay

import org.junit.Assert.*
import org.junit.Test

class RtspMessageLimitsTest {
    private fun wire(length: String) = "POST /command RTSP/1.0\r\nContent-Length: $length\r\n\r\n".toByteArray()
    private fun rejects(block: () -> Unit) {
        try { block(); fail("accepted invalid framing") } catch (_: IllegalArgumentException) { }
    }

    @Test fun invalidLengthsFailBeforeWaitingForBody() {
        for (length in listOf("-1", "+1", "2147483647", "2147483648", "99999999999999999999999", "x")) {
            rejects { RtspMessage.parseMessages(wire(length)) }
        }
        rejects { RtspMessage.parseMessages(wire("0\r\nContent-Length: 1")) }
        rejects { RtspMessage.parseMessages(wire("0\r\nTransfer-Encoding: chunked")) }
        assertEquals(1, RtspMessage.parseMessages(wire("00\r\nContent-Length: 0")).messages.size)
    }

    @Test fun messageLimitPreservesArbitraryCiphertextWithoutScanningIt() {
        val tail = ByteArray(40 * 1024) { 0xff.toByte() }
        val parsed = RtspMessage.parseMessages(wire("0") + tail, maxMessages = 1)
        assertEquals(1, parsed.messages.size)
        assertArrayEquals(tail, parsed.rest)
    }

    @Test fun everyFragmentAndPipelinePreservesOpaqueBodies() {
        val message = wire("4") + byteArrayOf(0, -1, 13, 10)
        for (split in 0 until message.size) {
            val first = RtspMessage.parseMessages(message.copyOfRange(0, split))
            assertTrue(first.messages.isEmpty())
            val second = RtspMessage.parseMessages(first.rest + message.copyOfRange(split, message.size) + message)
            assertEquals(2, second.messages.size)
            assertArrayEquals(byteArrayOf(0, -1, 13, 10), second.messages[1].body)
        }
    }

    @Test fun bodyAndHeaderBoundariesAndMaximumPng() {
        val body = ByteArray(1024 * 1024)
        assertEquals(body.size, RtspMessage.parseMessages(wire(body.size.toString()) + body).messages.single().body.size)
        rejects { RtspMessage.parseMessages(wire((body.size + 1).toString())) }
        rejects { RtspMessage.parseMessages(ByteArray(32 * 1024 + 1) { 65 }) }
        val png = ByteArray(512 * 1024) { (it % 251).toByte() }
        for (method in listOf("SETUP", "SET_PARAMETER")) {
            val plist = BplistCodec.encode(mapOf("cornerMask" to png))
            val head = "$method / RTSP/1.0\r\nContent-Length: ${plist.size}\r\n\r\n".toByteArray()
            val decoded = BplistCodec.decode(RtspMessage.parseMessages(head + plist).messages.single().body) as Map<*, *>
            assertArrayEquals(png, decoded["cornerMask"] as ByteArray)
        }
    }
}
