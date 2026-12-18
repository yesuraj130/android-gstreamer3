package com.example

import android.util.Base64
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLSocketFactory

data class ObsRequestResult(
    val ok: Boolean,
    val code: Int = 0,
    val comment: String = "",
    val data: JSONObject? = null
)

class ObsWebSocketClient(
    host: String,
    private val port: Int,
    private val password: String,
    private val listener: Listener
) {
    interface Listener {
        fun onLog(message: String)
        fun onConnected()
        fun onDisconnected(reason: String)
        fun onEvent(eventType: String, eventData: JSONObject)
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 3_000
        private const val SOCKET_READ_TIMEOUT_MS = 5_000
        private const val PING_INTERVAL_MS = 5_000L
        private const val PONG_DEADLINE_MS = 12_000L
        private const val INITIAL_RETRY_MS = 2_000L
        private const val MAX_RETRY_MS = 6_000L
        private const val MAX_FRAME_BYTES = 8 * 1024 * 1024

        // OBS WebSocket v5 EventSubscription bitmask:
        // General (1) | Scenes (4) | Inputs (8) | Transitions (16) | SceneItems (128) | Ui (1024) = 1181
        private const val EVENT_SUBSCRIPTIONS =
            (1 shl 0) or (1 shl 2) or (1 shl 3) or (1 shl 4) or (1 shl 7) or (1 shl 10)
    }

    private val useTls: Boolean
    private val cleanHost: String

    init {
        val trimmed = host.trim()
        when {
            trimmed.startsWith("wss://", ignoreCase = true) -> {
                useTls = true
                cleanHost = trimmed.substring(6).trim().trimEnd('/')
            }
            trimmed.startsWith("ws://", ignoreCase = true) -> {
                useTls = false
                cleanHost = trimmed.substring(5).trim().trimEnd('/')
            }
            else -> {
                useTls = false
                cleanHost = trimmed.trimEnd('/')
            }
        }
    }

    private class PendingRequest {
        val latch = CountDownLatch(1)
        @Volatile
        var result: ObsRequestResult = ObsRequestResult(ok = false, comment = "Connection closed")
    }

    private val stopped = AtomicBoolean(false)
    private val connected = AtomicBoolean(false)
    private val requestSeq = AtomicLong(0L)
    private val random = SecureRandom()
    private val writeLock = Any()
    private val pendingRequests = ConcurrentHashMap<String, PendingRequest>()

    @Volatile
    private var activeSocket: Socket? = null

    @Volatile
    private var activeOut: BufferedOutputStream? = null

    @Volatile
    private var workerThread: Thread? = null

    @Volatile
    private var lastRxMs: Long = 0L

    fun isConnected(): Boolean = connected.get() && !stopped.get()

    fun start() {
        if (stopped.get()) return
        if (cleanHost.isEmpty()) {
            listener.onDisconnected("OBS host is empty")
            return
        }
        val t = Thread({ runConnectionLoop() }, "ObsWsClient")
        t.isDaemon = true
        workerThread = t
        t.start()
    }

    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        connected.set(false)
        failAllPending("Client stopped")
        closeCurrentSocket()
        workerThread?.interrupt()
    }

    fun request(
        requestType: String,
        requestData: JSONObject? = null,
        timeoutMs: Long = 4_000L
    ): ObsRequestResult {
        if (stopped.get() || !connected.get()) {
            return ObsRequestResult(ok = false, comment = "Not connected")
        }
        val reqId = "req_${requestSeq.incrementAndGet()}"
        val pending = PendingRequest()
        pendingRequests[reqId] = pending

        try {
            val d = JSONObject().apply {
                put("requestType", requestType)
                put("requestId", reqId)
                if (requestData != null) {
                    put("requestData", requestData)
                }
            }
            val payload = JSONObject().apply {
                put("op", 6)
                put("d", d)
            }.toString()

            sendTextFrame(payload)

            if (!pending.latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                pendingRequests.remove(reqId)
                return ObsRequestResult(ok = false, comment = "Request timeout: $requestType")
            }
            return pending.result
        } catch (t: Throwable) {
            pendingRequests.remove(reqId)
            return ObsRequestResult(ok = false, comment = t.message ?: t.javaClass.simpleName)
        }
    }

    private fun runConnectionLoop() {
        var retryDelayMs = INITIAL_RETRY_MS
        var notifiedFailureAtLeastOnce = false

        while (!stopped.get()) {
            var socket: Socket? = null
            var pingThread: Thread? = null
            var disconnectedReason = "Disconnected"
            var wasIdentified = false

            try {
                listener.onLog("[OBS-WS] Connecting to $cleanHost:$port...")
                socket = openSocketAndHandshake()
                if (stopped.get()) break

                activeSocket = socket
                activeOut = BufferedOutputStream(socket.getOutputStream())
                lastRxMs = System.currentTimeMillis()

                val identifiedLatch = CountDownLatch(1)
                val authError = AtomicBoolean(false)

                pingThread = Thread({
                    runKeepAliveLoop(socket)
                }, "ObsWsKeepAlive").apply {
                    isDaemon = true
                    start()
                }

                val dis = DataInputStream(BufferedInputStream(socket.getInputStream()))
                var fragmentedOpcode = -1
                var fragmentBuffer: ByteArrayOutputStream? = null

                while (!stopped.get()) {
                    val frame = try {
                        readFrame(dis)
                    } catch (e: java.net.SocketTimeoutException) {
                        val idleMs = System.currentTimeMillis() - lastRxMs
                        if (idleMs > PONG_DEADLINE_MS) {
                            throw IOException("Keepalive timeout (${idleMs}ms)")
                        }
                        continue
                    }

                    lastRxMs = System.currentTimeMillis()

                    when (frame.opcode) {
                        0x8 -> {
                            disconnectedReason = parseCloseReason(frame.payload)
                            break
                        }
                        0x9 -> {
                            sendControlFrame(0xA, frame.payload)
                        }
                        0xA -> {
                            // Pong received; lastRxMs already updated
                        }
                        0x1 -> {
                            if (frame.fin) {
                                val text = String(frame.payload, Charsets.UTF_8)
                                handleTextMessage(text, identifiedLatch, authError)
                                if (connected.get() && !wasIdentified) {
                                    wasIdentified = true
                                    retryDelayMs = INITIAL_RETRY_MS
                                    notifiedFailureAtLeastOnce = false
                                    listener.onConnected()
                                }
                            } else {
                                fragmentedOpcode = 0x1
                                fragmentBuffer = ByteArrayOutputStream().apply { write(frame.payload) }
                            }
                        }
                        0x0 -> {
                            val buf = fragmentBuffer
                            if (fragmentedOpcode == 0x1 && buf != null) {
                                if (buf.size() + frame.payload.size > MAX_FRAME_BYTES) {
                                    throw IOException("Fragmented WebSocket message too large")
                                }
                                buf.write(frame.payload)
                                if (frame.fin) {
                                    val text = String(buf.toByteArray(), Charsets.UTF_8)
                                    fragmentedOpcode = -1
                                    fragmentBuffer = null
                                    handleTextMessage(text, identifiedLatch, authError)
                                    if (connected.get() && !wasIdentified) {
                                        wasIdentified = true
                                        retryDelayMs = INITIAL_RETRY_MS
                                        notifiedFailureAtLeastOnce = false
                                        listener.onConnected()
                                    }
                                }
                            }
                        }
                    }

                    if (authError.get()) {
                        disconnectedReason = "OBS WebSocket authentication/identify failed"
                        break
                    }
                }
            } catch (t: Throwable) {
                disconnectedReason = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
            } finally {
                val wasConn = connected.getAndSet(false)
                pingThread?.interrupt()
                closeCurrentSocket(socket)
                failAllPending(disconnectedReason)

                if (!stopped.get() && (wasConn || !notifiedFailureAtLeastOnce)) {
                    notifiedFailureAtLeastOnce = true
                    listener.onDisconnected(disconnectedReason)
                }
            }

            if (stopped.get()) break

            try {
                Thread.sleep(retryDelayMs)
            } catch (_: InterruptedException) {
                if (stopped.get()) break
            }
            retryDelayMs = (retryDelayMs * 2L).coerceAtMost(MAX_RETRY_MS)
        }
    }

    private fun runKeepAliveLoop(socket: Socket) {
        while (!stopped.get() && !socket.isClosed) {
            try {
                Thread.sleep(PING_INTERVAL_MS)
            } catch (_: InterruptedException) {
                break
            }
            if (stopped.get() || socket.isClosed) break
            val idleMs = System.currentTimeMillis() - lastRxMs
            if (idleMs > PONG_DEADLINE_MS) {
                try {
                    socket.close()
                } catch (_: Throwable) {
                }
                break
            }
            try {
                if (activeSocket === socket) {
                    sendControlFrame(0x9, byteArrayOf(1, 2, 3, 4))
                }
            } catch (_: Throwable) {
                try {
                    socket.close()
                } catch (_: Throwable) {
                }
                break
            }
        }
    }

    private fun openSocketAndHandshake(): Socket {
        val rawSocket = Socket()
        rawSocket.connect(InetSocketAddress(cleanHost, port), CONNECT_TIMEOUT_MS)
        rawSocket.soTimeout = SOCKET_READ_TIMEOUT_MS
        rawSocket.tcpNoDelay = true

        val socket = if (useTls) {
            val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                .createSocket(rawSocket, cleanHost, port, true)
            ssl.soTimeout = SOCKET_READ_TIMEOUT_MS
            ssl
        } else {
            rawSocket
        }

        val keyBytes = ByteArray(16)
        random.nextBytes(keyBytes)
        val wsKey = Base64.encodeToString(keyBytes, Base64.NO_WRAP)

        val hostHeader = if (cleanHost.contains(':') && !cleanHost.startsWith("[")) {
            "[$cleanHost]:$port"
        } else {
            "$cleanHost:$port"
        }
        val req = buildString {
            append("GET / HTTP/1.1\r\n")
            append("Host: ").append(hostHeader).append("\r\n")
            append("Upgrade: websocket\r\n")
            append("Connection: Upgrade\r\n")
            append("Sec-WebSocket-Key: ").append(wsKey).append("\r\n")
            append("Sec-WebSocket-Version: 13\r\n")
            append("\r\n")
        }

        val out = socket.getOutputStream()
        out.write(req.toByteArray(Charsets.US_ASCII))
        out.flush()

        val input = socket.getInputStream()
        val headerText = readHttpResponseHeaders(input)
        val firstLine = headerText.lineSequence().firstOrNull().orEmpty()
        if (!firstLine.contains("101")) {
            try {
                socket.close()
            } catch (_: Throwable) {
            }
            throw IOException("WebSocket upgrade failed: $firstLine")
        }
        return socket
    }

    private fun readHttpResponseHeaders(input: java.io.InputStream): String {
        val buf = ByteArrayOutputStream()
        var matched = 0
        while (buf.size() < 16_384) {
            val b = input.read()
            if (b == -1) throw EOFException("Unexpected EOF during WebSocket handshake")
            buf.write(b)
            matched = when {
                b == '\r'.code && (matched == 0 || matched == 2) -> matched + 1
                b == '\n'.code && (matched == 1 || matched == 3) -> matched + 1
                b == '\r'.code -> 1
                else -> 0
            }
            if (matched == 4) {
                return String(buf.toByteArray(), Charsets.US_ASCII)
            }
        }
        throw IOException("WebSocket HTTP response headers too large")
    }

    private fun handleTextMessage(
        text: String,
        identifiedLatch: CountDownLatch,
        authError: AtomicBoolean
    ) {
        val json = try {
            JSONObject(text)
        } catch (_: Throwable) {
            return
        }
        val op = json.optInt("op", -1)
        val d = json.optJSONObject("d") ?: JSONObject()

        when (op) {
            0 -> { // Hello
                val authObj = d.optJSONObject("authentication")
                val identifyData = JSONObject().apply {
                    put("rpcVersion", 1)
                    put("eventSubscriptions", EVENT_SUBSCRIPTIONS)
                    if (authObj != null) {
                        val challenge = authObj.optString("challenge", "")
                        val salt = authObj.optString("salt", "")
                        if (challenge.isNotEmpty() && salt.isNotEmpty()) {
                            put("authentication", computeObsAuth(password, salt, challenge))
                        }
                    }
                }
                val identify = JSONObject().apply {
                    put("op", 1)
                    put("d", identifyData)
                }.toString()
                sendTextFrame(identify)
            }
            2 -> { // Identified
                connected.set(true)
                identifiedLatch.countDown()
                listener.onLog("[OBS-WS] Identified with OBS (rpcVersion=${d.optInt("negotiatedRpcVersion", 1)})")
            }
            5 -> { // Event
                val eventType = d.optString("eventType", "")
                if (eventType.isNotEmpty()) {
                    val eventData = d.optJSONObject("eventData") ?: JSONObject()
                    listener.onEvent(eventType, eventData)
                }
            }
            7 -> { // RequestResponse
                val reqId = d.optString("requestId", "")
                val pending = pendingRequests.remove(reqId)
                if (pending != null) {
                    val status = d.optJSONObject("requestStatus")
                    val ok = status?.optBoolean("result", false) ?: false
                    val code = status?.optInt("code", 0) ?: 0
                    val comment = status?.optString("comment", "").orEmpty()
                    val responseData = d.optJSONObject("responseData")
                    pending.result = ObsRequestResult(
                        ok = ok,
                        code = code,
                        comment = comment,
                        data = responseData
                    )
                    pending.latch.countDown()
                }
            }
            else -> {
                if (op < 0) {
                    authError.set(true)
                }
            }
        }
    }

    private fun computeObsAuth(password: String, salt: String, challenge: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val secretHash = md.digest((password + salt).toByteArray(Charsets.UTF_8))
        val base64Secret = Base64.encodeToString(secretHash, Base64.NO_WRAP)
        md.reset()
        val authHash = md.digest((base64Secret + challenge).toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(authHash, Base64.NO_WRAP)
    }

    private class WsFrame(
        val fin: Boolean,
        val opcode: Int,
        val payload: ByteArray
    )

    private fun readFrame(dis: DataInputStream): WsFrame {
        val b0 = dis.readUnsignedByte()
        val b1 = dis.readUnsignedByte()

        val fin = (b0 and 0x80) != 0
        val opcode = b0 and 0x0F
        val masked = (b1 and 0x80) != 0
        var payloadLen = (b1 and 0x7F).toLong()

        if (payloadLen == 126L) {
            payloadLen = dis.readUnsignedShort().toLong()
        } else if (payloadLen == 127L) {
            payloadLen = dis.readLong()
        }

        if (payloadLen < 0 || payloadLen > MAX_FRAME_BYTES) {
            throw IOException("Invalid WebSocket frame length: $payloadLen")
        }

        val maskKey = if (masked) ByteArray(4).also { dis.readFully(it) } else null
        val payload = ByteArray(payloadLen.toInt())
        if (payload.isNotEmpty()) {
            dis.readFully(payload)
            if (maskKey != null) {
                for (i in payload.indices) {
                    payload[i] = (payload[i].toInt() xor maskKey[i and 3].toInt()).toByte()
                }
            }
        }
        return WsFrame(fin, opcode, payload)
    }

    private fun sendTextFrame(text: String) {
        sendFrame(0x1, text.toByteArray(Charsets.UTF_8))
    }

    private fun sendControlFrame(opcode: Int, payload: ByteArray) {
        val trimmed = if (payload.size > 125) payload.copyOf(125) else payload
        sendFrame(opcode, trimmed)
    }

    private fun sendFrame(opcode: Int, payload: ByteArray) {
        val out = activeOut ?: throw IOException("WebSocket not writable")
        synchronized(writeLock) {
            val maskKey = ByteArray(4)
            random.nextBytes(maskKey)

            val header = ByteArrayOutputStream(14)
            header.write(0x80 or (opcode and 0x0F))

            val len = payload.size
            when {
                len <= 125 -> header.write(0x80 or len)
                len <= 65535 -> {
                    header.write(0x80 or 126)
                    header.write((len ushr 8) and 0xFF)
                    header.write(len and 0xFF)
                }
                else -> {
                    header.write(0x80 or 127)
                    val lenL = len.toLong()
                    for (shift in 56 downTo 0 step 8) {
                        header.write(((lenL ushr shift) and 0xFFL).toInt())
                    }
                }
            }
            header.write(maskKey)
            out.write(header.toByteArray())

            if (payload.isNotEmpty()) {
                val masked = ByteArray(payload.size)
                for (i in payload.indices) {
                    masked[i] = (payload[i].toInt() xor maskKey[i and 3].toInt()).toByte()
                }
                out.write(masked)
            }
            out.flush()
        }
    }

    private fun parseCloseReason(payload: ByteArray): String {
        if (payload.size < 2) return "OBS WebSocket closed"
        val code = ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
        val msg = if (payload.size > 2) String(payload, 2, payload.size - 2, Charsets.UTF_8) else ""
        return if (msg.isNotBlank()) "Closed ($code): $msg" else "Closed ($code)"
    }

    private fun failAllPending(reason: String) {
        val it = pendingRequests.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            it.remove()
            entry.value.result = ObsRequestResult(ok = false, comment = reason)
            entry.value.latch.countDown()
        }
    }

    private fun closeCurrentSocket(expected: Socket? = null) {
        val s = if (expected != null) {
            if (activeSocket === expected) activeSocket else expected
        } else {
            activeSocket
        }
        if (activeSocket === s) {
            activeSocket = null
            activeOut = null
        }
        try {
            s?.close()
        } catch (_: Throwable) {
        }
    }
}
