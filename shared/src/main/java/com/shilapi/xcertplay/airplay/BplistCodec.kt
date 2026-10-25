package com.shilapi.xcertplay.airplay

/**
 * Minimal Apple binary property list (bplist00) codec for the CarPlay control channel.
 *
 * It covers the subset the stack emits and reads: dictionaries, arrays, ASCII and UTF-16
 * strings, raw data, non-negative integers, 32/64-bit reals, and booleans. Dictionary keys are
 * serialized in insertion order, matching the reference implementation this stack targets.
 */
object BplistCodec {
    private val magic = "bplist00".toByteArray(Charsets.US_ASCII)

    /** Local to a request; outer command and its one embedded plist share this budget. */
    class DecodeBudget {
        internal var nodes = 16_384
        private var copied = 4 * 1024 * 1024
        internal fun copyBytes(count: Long) {
            require(count >= 0 && count <= copied) { "bplist: copy budget exceeded" }
            copied -= count.toInt()
        }
        internal fun enter(depth: Int) {
            require(depth <= 64 && nodes > 0) { "bplist: expansion budget exceeded" }
            nodes--
        }
    }

    fun decode(bytes: ByteArray, budget: DecodeBudget = DecodeBudget()): Any? {
        require(bytes.size >= 40) { "bplist: too short" }
        require(magic.indices.all { bytes[it] == magic[it] }) { "bplist: bad magic" }
        val trailer = bytes.size - 32
        val offsetSize = bytes[trailer + 6].toInt() and 0xff
        val refSize = bytes[trailer + 7].toInt() and 0xff
        require(offsetSize in 1..8 && refSize in 1..8) { "bplist: bad widths" }
        val numObjects = boundedUnsigned(bytes, trailer + 8, 8, 16_384)
        require(numObjects > 0) { "bplist: empty table" }
        val topObject = boundedUnsigned(bytes, trailer + 16, 8, numObjects - 1)
        val offsetTable = boundedUnsigned(bytes, trailer + 24, 8, trailer)
        require(offsetTable >= 8 && numObjects <= (trailer - offsetTable) / offsetSize) { "bplist: bad offset table" }
        val offsets = IntArray(numObjects) { index ->
            boundedUnsigned(bytes, offsetTable + index * offsetSize, offsetSize, offsetTable - 1).also {
                require(it >= 8) { "bplist: bad object offset" }
            }
        }
        return Decoder(bytes, offsets, refSize, offsetTable, budget).read(topObject, 1)
    }

    /** For structural quantities, never truncate the high bits or accept negative values. */
    private fun boundedUnsigned(bytes: ByteArray, offset: Int, size: Int, maximum: Int): Int {
        require(offset >= 0 && size in 1..8 && size <= bytes.size - offset && maximum >= 0) { "bplist: truncated integer" }
        var value = 0L
        for (i in 0 until size) {
            val next = bytes[offset + i].toInt() and 255
            val candidate = value * 256 + next // value is bounded to Int before every iteration.
            require(candidate <= maximum) { "bplist: quantity out of range" }
            value = candidate
        }
        return value.toInt()
    }

    fun encode(root: Any?): ByteArray {
        val nodes = ArrayList<Node>()

        fun add(value: Any?): Int {
            val index = nodes.size
            nodes.add(Leaf(ByteArray(0)))
            when (value) {
                is Boolean -> nodes[index] = Leaf(byteArrayOf(if (value) 0x09 else 0x08))
                is java.math.BigInteger -> {
                    require(value.signum() >= 0) { "bplist: negative integers are not supported" }
                    require(value.bitLength() <= 64) { "bplist: integer exceeds 64 bits" }
                    nodes[index] = Leaf(encodeUnsignedInt(value))
                }
                is Byte, is Short, is Int, is Long -> {
                    val number = (value as Number).toLong()
                    nodes[index] = if (number >= 0) {
                        Leaf(encodeInt(number))
                    } else {
                        Leaf(byteArrayOf(0x23) + bigEndian(number.toDouble().toRawBits(), 8))
                    }
                }
                is Float, is Double -> {
                    val number = (value as Number).toDouble()
                    nodes[index] = Leaf(byteArrayOf(0x23) + bigEndian(number.toRawBits(), 8))
                }
                is String -> nodes[index] = Leaf(encodeString(value))
                is ByteArray -> nodes[index] = Leaf(marker(0x4, value.size) + value)
                is List<*> -> {
                    val refs = value.map { add(it) }.toIntArray()
                    nodes[index] = Container(marker(0xa, value.size), refs)
                }
                is Map<*, *> -> {
                    val entries = value.entries.toList()
                    val keyRefs = entries.map { add(it.key.toString()) }.toIntArray()
                    val valueRefs = entries.map { add(it.value) }.toIntArray()
                    nodes[index] = Container(marker(0xd, entries.size), keyRefs + valueRefs)
                }
                else -> throw IllegalArgumentException("bplist: unsupported value $value")
            }
            return index
        }

        val topIndex = add(root)
        val refSize = when {
            nodes.size > 0xffff -> 4
            nodes.size > 0xff -> 2
            else -> 1
        }

        val parts = ArrayList<ByteArray>(nodes.size + 2)
        parts.add(magic)
        var cursor = magic.size
        val offsets = ArrayList<Int>(nodes.size)
        for (node in nodes) {
            offsets.add(cursor)
            val serialized = when (node) {
                is Leaf -> node.body
                is Container -> node.head + refBytes(node.refs, refSize)
            }
            parts.add(serialized)
            cursor += serialized.size
        }

        val offsetTableOffset = cursor
        val offsetSize = when {
            cursor > 0xffff -> 4
            cursor > 0xff -> 2
            else -> 1
        }
        for (offset in offsets) parts.add(bigEndian(offset.toLong(), offsetSize))

        val trailer = ByteArray(32)
        trailer[6] = offsetSize.toByte()
        trailer[7] = refSize.toByte()
        writeBigEndian(trailer, 8, nodes.size.toLong(), 8)
        writeBigEndian(trailer, 16, topIndex.toLong(), 8)
        writeBigEndian(trailer, 24, offsetTableOffset.toLong(), 8)
        parts.add(trailer)
        return concatBytes(*parts.toTypedArray())
    }

    private class Decoder(
        val bytes: ByteArray, val offsets: IntArray, val refSize: Int,
        val end: Int, val budget: DecodeBudget,
    ) {
        private val active = BooleanArray(offsets.size)
        private fun span(position: Int, size: Long) {
            require(position in 8..end && size >= 0 && size <= end - position) { "bplist: object outside object region" }
        }
        fun read(index: Int, depth: Int): Any? {
            budget.enter(depth)
            require(!active[index]) { "bplist: cycle" }
            active[index] = true
            try {
                var position = offsets[index]
                span(position, 1)
                val marker = bytes[position++].toInt() and 255
                val type = marker ushr 4
                val nibble = marker and 15
                fun count(): Int {
                    if (nibble != 15) return nibble
                    span(position, 1)
                    val lengthMarker = bytes[position++].toInt() and 255
                    require(lengthMarker ushr 4 == 1 && (lengthMarker and 15) <= 3) { "bplist: invalid length marker" }
                    val width = 1 shl (lengthMarker and 15)
                    span(position, width.toLong())
                    return boundedUnsigned(bytes, position, width, end).also { position += width }
                }
                fun integer(width: Int): Long {
                    span(position, width.toLong())
                    return readBigEndianLong(bytes, position.toLong(), width)
                }
                fun ref(at: Int) = boundedUnsigned(bytes, at, refSize, offsets.size - 1)
                return when (type) {
                    0 -> when (nibble) {
                        0 -> null
                        8 -> false
                        9 -> true
                        else -> throw IllegalArgumentException("bplist: unsupported primitive")
                    }
                    1 -> {
                        require(nibble <= 4) { "bplist: invalid integer width" }
                        integer(1 shl nibble) // Preserve low 64 bits of legal 16-byte integers.
                    }
                    2 -> when (nibble) {
                        2 -> Float.fromBits(integer(4).toInt())
                        3 -> Double.fromBits(integer(8))
                        else -> throw IllegalArgumentException("bplist: invalid real")
                    }
                    3 -> {
                        require(nibble == 3) { "bplist: invalid date" }
                        java.util.Date(Math.round((Double.fromBits(integer(8)) + APPLE_EPOCH_SECONDS) * 1000))
                    }
                    8 -> integer(nibble + 1)
                    4, 5, 6 -> {
                        val count = count()
                        val length = count.toLong() * if (type == 6) 2 else 1
                        span(position, length)
                        // String storage plus conservative temporary charset copy, before allocation.
                        budget.copyBytes(if (type == 4) length else length * 4)
                        when (type) {
                            4 -> bytes.copyOfRange(position, position + length.toInt())
                            5 -> String(bytes, position, length.toInt(), Charsets.US_ASCII)
                            else -> String(bytes, position, length.toInt(), Charsets.UTF_16BE)
                        }
                    }
                    10, 12, 13 -> {
                        val count = count()
                        val refs = count.toLong() * if (type == 13) 2 else 1
                        require(refs <= budget.nodes) { "bplist: container exceeds remaining nodes" }
                        span(position, refs * refSize)
                        if (type == 13) {
                            val result = LinkedHashMap<String, Any?>(count)
                            repeat(count) { i ->
                                val keyIndex = ref(position + i * refSize)
                                val keyType = (bytes[offsets[keyIndex]].toInt() and 255) ushr 4
                                require(keyType == 5 || keyType == 6) { "bplist: dictionary key is not a string" }
                                val key = read(keyIndex, depth + 1) as String
                                result[key] = read(ref(position + (count + i) * refSize), depth + 1)
                            }
                            result
                        } else {
                            val result = ArrayList<Any?>(count)
                            repeat(count) { result.add(read(ref(position + it * refSize), depth + 1)) }
                            result
                        }
                    }
                    else -> throw IllegalArgumentException("bplist: unsupported object type")
                }
            } finally {
                active[index] = false
            }
        }
    }

    private fun encodeString(value: String): ByteArray {
        val ascii = value.all { it.code <= 0x7f }
        return if (ascii) {
            marker(0x5, value.length) + value.toByteArray(Charsets.US_ASCII)
        } else {
            marker(0x6, value.length) + value.toByteArray(Charsets.UTF_16BE)
        }
    }

    private fun encodeInt(number: Long): ByteArray {
        val size = when {
            number > 0xffffffffL -> 8
            number > 0xffffL -> 4
            number > 0xffL -> 2
            else -> 1
        }
        val log = when (size) {
            8 -> 3
            4 -> 2
            2 -> 1
            else -> 0
        }
        return byteArrayOf((0x10 or log).toByte()) + bigEndian(number, size)
    }

    private fun encodeUnsignedInt(number: java.math.BigInteger): ByteArray {
        val size = when {
            number.bitLength() > 32 -> 8
            number.bitLength() > 16 -> 4
            number.bitLength() > 8 -> 2
            else -> 1
        }
        val log = when (size) {
            8 -> 3
            4 -> 2
            2 -> 1
            else -> 0
        }
        val raw = number.toByteArray()
        val payload = ByteArray(size)
        val skip = if (raw.size > 1 && raw[0] == 0.toByte()) 1 else 0
        val count = raw.size - skip
        require(count <= size) { "bplist: integer exceeds width" }
        raw.copyInto(payload, size - count, skip, raw.size)
        return byteArrayOf((0x10 or log).toByte()) + payload
    }

    private fun marker(type: Int, count: Int): ByteArray {
        if (count < 0x0f) return byteArrayOf(((type shl 4) or count).toByte())
        val size = when {
            count > 0xffff -> 4
            count > 0xff -> 2
            else -> 1
        }
        val log = when (size) {
            4 -> 2
            2 -> 1
            else -> 0
        }
        return byteArrayOf(((type shl 4) or 0x0f).toByte(), (0x10 or log).toByte()) +
            bigEndian(count.toLong(), size)
    }

    private fun refBytes(refs: IntArray, refSize: Int): ByteArray {
        val output = ByteArray(refs.size * refSize)
        for (index in refs.indices) writeBigEndian(output, index * refSize, refs[index].toLong(), refSize)
        return output
    }

    private fun bigEndian(value: Long, size: Int): ByteArray {
        val output = ByteArray(size)
        writeBigEndian(output, 0, value, size)
        return output
    }

    private fun writeBigEndian(target: ByteArray, offset: Int, value: Long, size: Int) {
        var current = value
        for (index in size - 1 downTo 0) {
            target[offset + index] = (current and 0xff).toByte()
            current = current ushr 8
        }
    }

    private fun readBigEndianLong(bytes: ByteArray, offset: Long, size: Int): Long {
        var value = 0L
        var base = offset.toInt()
        for (index in 0 until size) {
            value = (value shl 8) or (bytes[base + index].toLong() and 0xffL)
        }
        return value
    }

    private sealed class Node
    private class Leaf(val body: ByteArray) : Node()
    private class Container(val head: ByteArray, val refs: IntArray) : Node()

    private const val APPLE_EPOCH_SECONDS = 978_307_200.0
}
