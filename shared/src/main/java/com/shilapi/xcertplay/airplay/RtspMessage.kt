package com.shilapi.xcertplay.airplay

/**
 * RTSP/HTTP-style request framing for the CarPlay control channel.
 *
 * The control connection on TCP :7000 speaks a text request line plus headers plus an optional
 * body, using the same framing RTSP and HTTP share. Encryption, once pair-verify completes, wraps
 * this framing in a separate layer.
 */
object RtspMessage {
    data class Request(
        val method: String,
        val path: String,
        val protocol: String,
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    data class Response(
        val protocol: String? = null,
        val status: Int? = null,
        val statusText: String? = null,
        val headers: Map<String, String> = emptyMap(),
        val body: ByteArray = ByteArray(0),
    )

    data class Parsed(val messages: List<Request>, val rest: ByteArray)

    private val headerEnd = "\r\n\r\n".toByteArray(Charsets.US_ASCII)
    private val statusText = mapOf(
        200 to "OK",
        400 to "Bad Request",
        404 to "Not Found",
        500 to "Internal Server Error",
    )

    data class ReceivePolicy(
        val maxHeaderBytes: Int = 32 * 1024,
        val maxBodyBytes: Int = 1024 * 1024,
        val maxMessageBytes: Int = 32 * 1024 + 1024 * 1024,
    )

    val CONTROL = ReceivePolicy()

    /** One per channel; the service's shared timer checks the published absolute deadline. */
    class ReceiveBudget {
        @Volatile private var deadline = Long.MAX_VALUE
        private var phase = 0
        fun append(current: ByteArray, incoming: ByteArray): ByteArray {
            require(incoming.size <= 1152 * 1024 - current.size) { "plaintext receive budget exceeded" }
            return current + incoming
        }
        fun appendEncrypted(current: ByteArray, incoming: ByteArray): ByteArray {
            require(incoming.size <= 81_937 - current.size) { "encrypted receive budget exceeded" }
            return current + incoming
        }
        fun update(rest: ByteArray, encryptedPartial: Boolean, now: Long = System.nanoTime(), newMessage: Boolean = false) {
            val next = when {
                rest.isEmpty() -> if (encryptedPartial) 1 else 0
                indexOf(rest, headerEnd, 0, minOf(rest.size, CONTROL.maxHeaderBytes)) != null -> 2
                else -> 1
            }
            if (newMessage || next != phase) {
                phase = next
                deadline = when (next) {
                    1 -> now + 15_000_000_000L
                    2 -> now + 30_000_000_000L
                    else -> Long.MAX_VALUE
                }
            }
        }
        fun expired(now: Long): Boolean = deadline != Long.MAX_VALUE && now - deadline >= 0
    }

    /** No inspection of the raw tail after maxMessages (it may already be encrypted). */
    fun parseMessages(buffer: ByteArray, policy: ReceivePolicy = CONTROL, maxMessages: Int = Int.MAX_VALUE): Parsed {
        require(maxMessages > 0)

        val messages = ArrayList<Request>()
        var offset = 0
        while (offset < buffer.size) {
            val searchEnd = minOf(buffer.size, offset.toLong().plus(policy.maxHeaderBytes).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            val headerEndIndex = indexOf(buffer, headerEnd, offset, searchEnd)
            if (headerEndIndex == null) {
                require(buffer.size - offset < policy.maxHeaderBytes) { "RTSP header too large" }
                break
            }
            val headerBytes = headerEndIndex - offset + headerEnd.size
            require(headerBytes <= policy.maxHeaderBytes) { "RTSP header too large" }
            val headerText = String(buffer, offset, headerEndIndex - offset, Charsets.US_ASCII)
            val lines = headerText.split("\r\n")
            if (lines.isEmpty()) {
                offset = headerEndIndex + headerEnd.size
                continue
            }
            val requestLine = lines.first().split(" ", limit = 3)
            val headers = HashMap<String, String>()
            for (line in lines.drop(1)) {
                val separator = line.indexOf(':')
                if (separator == -1) continue
                val name = line.substring(0, separator).trim().lowercase()
                val value = line.substring(separator + 1).trim()
                require(name != "transfer-encoding") { "unsupported Transfer-Encoding" }
                if (name == "content-length") {
                    val length = checkedLength(value, policy.maxBodyBytes)
                    headers[name]?.let { require(checkedLength(it, policy.maxBodyBytes) == length) { "conflicting Content-Length" } }
                }
                headers[name] = value
            }
            val bodyStart = headerEndIndex + headerEnd.size
            val contentLength = headers["content-length"]?.let { checkedLength(it, policy.maxBodyBytes) } ?: 0
            require(headerBytes <= policy.maxMessageBytes && contentLength <= policy.maxMessageBytes - headerBytes) { "RTSP message too large" }
            if (contentLength > buffer.size - bodyStart) break
            val bodyEnd = bodyStart + contentLength
            messages.add(
                Request(
                    method = requestLine[0],
                    path = requestLine.getOrElse(1) { "" },
                    protocol = requestLine.getOrElse(2) { "RTSP/1.0" },
                    headers = headers,
                    body = buffer.copyOfRange(bodyStart, bodyEnd),
                ),
            )
            offset = bodyEnd
            if (messages.size == maxMessages) break
        }
        return Parsed(messages, buffer.copyOfRange(offset, buffer.size))
    }

    /** Builds a response, echoing the request protocol and CSeq. */
    fun buildResponse(request: Request, response: Response): ByteArray {
        val protocol = response.protocol ?: request.protocol
        val status = response.status ?: 200
        val statusLine = response.statusText ?: statusText[status] ?: "OK"
        val body = response.body
        val headers = LinkedHashMap<String, String>(response.headers)
        request.headers["cseq"]?.let { headers["CSeq"] = it }
        headers["Content-Length"] = body.size.toString()

        val head = buildString {
            append(protocol).append(' ').append(status).append(' ').append(statusLine).append("\r\n")
            for ((name, value) in headers) append(name).append(": ").append(value).append("\r\n")
            append("\r\n")
        }
        return head.toByteArray(Charsets.US_ASCII) + body
    }

    private fun checkedLength(value: String, maximum: Int): Int {
        require(value.isNotEmpty() && value.all { it in '0'..'9' }) { "invalid Content-Length" }
        var length = 0
        for (digit in value) {
            val next = digit - '0'
            require(length <= (maximum - next) / 10) { "Content-Length too large" }
            length = length * 10 + next
        }
        require(length <= maximum) { "Content-Length too large" }
        return length
    }

    private fun indexOf(source: ByteArray, target: ByteArray, start: Int, end: Int = source.size): Int? {
        if (target.isEmpty()) return start
        val first = target[0]
        for (index in start..end - target.size) {
            if (source[index] == first && matches(source, index, target)) return index
        }
        return null
    }

    private fun matches(source: ByteArray, offset: Int, target: ByteArray): Boolean {
        for (index in target.indices) {
            if (source[offset + index] != target[index]) return false
        }
        return true
    }
}
