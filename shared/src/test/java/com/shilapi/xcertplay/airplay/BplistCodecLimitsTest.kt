package com.shilapi.xcertplay.airplay

import java.math.BigInteger
import org.junit.Assert.*
import org.junit.Test

class BplistCodecLimitsTest {
    private fun rejects(block: () -> Unit) {
        try { block(); fail("accepted invalid plist") } catch (_: IllegalArgumentException) { }
    }
    // Independent one-byte-reference fixture, including graphs the encoder cannot produce.
    private fun graph(vararg objects: ByteArray): ByteArray {
        val body = objects.fold(ByteArray(0)) { a, b -> a + b }
        var offset = 8
        val offsets = objects.map { obj -> offset.toByte().also { offset += obj.size } }.toByteArray()
        val trailer = ByteArray(32)
        trailer[6] = 1; trailer[7] = 1
        trailer[15] = objects.size.toByte(); trailer[31] = (8 + body.size).toByte()
        return "bplist00".toByteArray() + body + offsets + trailer
    }
    // Independent fixture: array object references the following true object.
    // Offset/reference widths are byte counts, not integer-object exponent markers.
    private fun widthFixture(offsetWidth: Int, refWidth: Int): ByteArray {
        fun unsigned(value: Int, width: Int) = ByteArray(width) { i ->
            if (width - i > 4) 0 else (value ushr ((width - i - 1) * 8)).toByte()
        }
        val trueOffset = 9 + refWidth
        val tableOffset = trueOffset + 1
        val trailer = ByteArray(32)
        trailer[6] = offsetWidth.toByte()
        trailer[7] = refWidth.toByte()
        unsigned(2, 8).copyInto(trailer, 8)
        unsigned(tableOffset, 8).copyInto(trailer, 24)
        return "bplist00".toByteArray() + byteArrayOf(0xa1.toByte()) + unsigned(1, refWidth) +
            byteArrayOf(9) + unsigned(8, offsetWidth) + unsigned(trueOffset, offsetWidth) + trailer
    }

    @Test fun allByteCountWidthsIncludingThreeFiveSixSevenDecodeIndependently() {
        for (offsetWidth in 1..8) for (refWidth in 1..8) {
            assertEquals("offset=$offsetWidth ref=$refWidth", listOf(true),
                BplistCodec.decode(widthFixture(offsetWidth, refWidth)))
        }
        val hex = "62706c6973743030a10000010900000800000c000000000000030300000000000000020000000000000000000000000000000d"
        val bytes = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        assertEquals(listOf(true), BplistCodec.decode(bytes))
    }

    @Test fun invalidWidthsAndWideOutOfRangeQuantitiesStillFail() {
        for (field in listOf(6, 7)) for (width in listOf(0, 9, 255)) {
            val bad = widthFixture(3, 3)
            bad[bad.size - 32 + field] = width.toByte()
            rejects { BplistCodec.decode(bad) }
        }
        for (width in listOf(3, 5, 6, 7)) {
            val badRef = widthFixture(width, width)
            badRef[9] = 0x80.toByte() // High bits must not be truncated to a valid index.
            rejects { BplistCodec.decode(badRef) }
            val badIndex = widthFixture(width, width)
            badIndex[8 + width] = 2 // Only object indices 0 and 1 exist.
            rejects { BplistCodec.decode(badIndex) }
            val badOffset = widthFixture(width, width)
            badOffset[10 + width] = 0x80.toByte()
            rejects { BplistCodec.decode(badOffset) }
            val outsideRegion = widthFixture(width, width)
            outsideRegion[10 + width + width - 1] = (10 + width).toByte()
            rejects { BplistCodec.decode(outsideRegion) }
            val valid = widthFixture(width, width)
            val truncatedTable = valid.copyOfRange(0, valid.size - 33) + valid.copyOfRange(valid.size - 32, valid.size)
            rejects { BplistCodec.decode(truncatedTable) }
        }
    }

    @Test fun cyclesAndMalformedStructuresAreRejected() {
        rejects { BplistCodec.decode(graph(byteArrayOf(0xa1.toByte(), 0))) }
        rejects { BplistCodec.decode(graph(byteArrayOf(0xa1.toByte(), 1), byteArrayOf(0xa1.toByte(), 0))) }
        rejects { BplistCodec.decode(graph(byteArrayOf(0xa1.toByte(), 8))) }
        rejects { BplistCodec.decode(graph(byteArrayOf(0x4f, 0x50, 1))) }
        val bad = graph(byteArrayOf(0x09)); bad[bad.size - 17] = 0x7f
        rejects { BplistCodec.decode(bad) }
        rejects { BplistCodec.decode(graph(byteArrayOf(0xd1.toByte(), 1, 1), byteArrayOf(0xa0.toByte()))) }
    }
    @Test fun depthIsRootOneAndSharedDagIsNotACycle() {
        fun chain(depth: Int): Any = if (depth == 1) "leaf" else listOf(chain(depth - 1))
        assertNotNull(BplistCodec.decode(BplistCodec.encode(chain(64))))
        rejects { BplistCodec.decode(BplistCodec.encode(chain(65))) }
        val small = graph(byteArrayOf(0xa2.toByte(), 1, 1), byteArrayOf(0x51, 65))
        assertEquals(listOf("A", "A"), BplistCodec.decode(small))
        val nodes = (0..15).map { if (it == 15) byteArrayOf(0x09) else byteArrayOf(0xa2.toByte(), (it + 1).toByte(), (it + 1).toByte()) }
        rejects { BplistCodec.decode(graph(*nodes.toTypedArray())) }
    }
    @Test fun copiedAndExpandedBudgetsAreCumulativeAcrossNestedDecode() {
        val budget = BplistCodec.DecodeBudget()
        val blob = BplistCodec.encode(ByteArray(3 * 1024 * 1024))
        assertEquals(3 * 1024 * 1024, (BplistCodec.decode(blob, budget) as ByteArray).size)
        rejects { BplistCodec.decode(BplistCodec.encode(ByteArray(2 * 1024 * 1024)), budget) }
        assertEquals(16383, (BplistCodec.decode(BplistCodec.encode(List(16383) { true })) as List<*>).size)
        rejects { BplistCodec.decode(BplistCodec.encode(List(16384) { true })) }
        assertEquals("導航", BplistCodec.decode(BplistCodec.encode("導航")))
        assertEquals(1L, BplistCodec.decode(graph(byteArrayOf(0x80.toByte(), 1))))
        assertEquals(listOf(true), BplistCodec.decode(graph(byteArrayOf(0xc1.toByte(), 1), byteArrayOf(9))))
        assertEquals(1L, BplistCodec.decode(graph(byteArrayOf(0x14) + ByteArray(15) + byteArrayOf(1))))
    }
    @Test fun uint64FixedWidthsPreserveAllBits() {
        for (bits in listOf(0, 8, 16, 24, 32, 48, 55, 56, 63, 64)) {
            val value = if (bits == 64) BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE) else BigInteger.ONE.shiftLeft(bits)
            val encoded = BplistCodec.encode(value)
            val width = 1 shl (encoded[8].toInt() and 15)
            assertEquals(value, BigInteger(1, encoded.copyOfRange(9, 9 + width)))
            assertEquals(value.toLong(), BplistCodec.decode(encoded))
        }
        rejects { BplistCodec.encode(BigInteger.valueOf(-1)) }
        rejects { BplistCodec.encode(BigInteger.ONE.shiftLeft(64)) }
    }
}
