package com.custom.gmapsbridge.server

import com.custom.gmapsbridge.parser.AuthErrorPayload
import com.custom.gmapsbridge.parser.HealthPayload
import com.custom.gmapsbridge.parser.HelloAckPayload
import com.custom.gmapsbridge.parser.NavEvent
import com.custom.gmapsbridge.parser.NavIdlePayload
import com.custom.gmapsbridge.parser.NavJson
import com.custom.gmapsbridge.parser.PongPayload
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLContext

/**
 * Lightweight embedded HTTP + RFC 6455 WebSocket server supporting:
 * - `GET /health` -> JSON server status
 * - `GET /state`  -> latest cached `nav_update` or `nav_idle` JSON
 * - `GET /nav`    -> WebSocket endpoint authenticated via `?token=` or initial `hello` frame
 * - Optional TLS (`wss://`) when [sslContext] is provided.
 */
class NavWebSocketServer(
    private val bindHost: String,
    private val port: Int,
    private val authToken: String,
    private val bridgeVersion: String = "1.0.0",
    private val sslContext: SSLContext? = null,
    private val onClientCountChanged: (Int) -> Unit = {},
    private val onClientMetaChanged: (clientVersion: String?, clientProtocol: Int?) -> Unit = { _, _ -> }
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var executor: ExecutorService? = null
    private val clients = CopyOnWriteArraySet<WsClientSession>()

    @Volatile
    private var latestEvent: NavEvent = NavEvent.Idle(
        NavIdlePayload(timestampMs = System.currentTimeMillis(), reason = "idle")
    )

    val isRunning: Boolean get() = running.get()
    val connectedClientCount: Int get() = clients.count { it.authenticated }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val addr = InetAddress.getByName(bindHost)
        val ss = if (sslContext != null) {
            sslContext.serverSocketFactory.createServerSocket(port, 32, addr)
        } else {
            ServerSocket(port, 32, addr)
        }
        ss.reuseAddress = true
        serverSocket = ss

        val pool = Executors.newCachedThreadPool()
        executor = pool
        pool.execute { acceptLoop(ss, pool) }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { serverSocket?.close() }
        serverSocket = null
        clients.forEach { it.closeQuietly() }
        clients.clear()
        onClientCountChanged(0)
        onClientMetaChanged(null, null)
        executor?.shutdownNow()
        executor = null
    }

    fun broadcast(event: NavEvent) {
        latestEvent = event
        val json = event.toJson()
        val pool = executor ?: return
        val snapshot = clients.filter { it.authenticated }
        if (snapshot.isEmpty()) return
        runCatching {
            pool.execute {
                for (client in snapshot) {
                    client.sendTextAsync(json)
                }
            }
        }
    }

    fun getLatestEvent(): NavEvent = latestEvent

    private fun acceptLoop(ss: ServerSocket, pool: ExecutorService) {
        while (running.get() && !ss.isClosed) {
            try {
                val socket = ss.accept()
                socket.tcpNoDelay = true
                socket.keepAlive = true
                pool.execute { handleConnection(socket) }
            } catch (_: IOException) {
                if (!running.get()) break
            }
        }
    }

    private fun handleConnection(socket: Socket) {
        try {
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()

            val requestLine = readHttpLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) {
                writeHttpResponse(output, 400, "Bad Request", """{"error":"bad_request"}""")
                return
            }

            val fullPath = parts[1]
            val path = fullPath.substringBefore('?')
            val query = fullPath.substringAfter('?', "")
            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = readHttpLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val key = line.substring(0, colon).trim().lowercase()
                    val value = line.substring(colon + 1).trim()
                    headers[key] = value
                }
            }

            when (path) {
                "/health" -> {
                    val body = NavJson.encodeToString(
                        HealthPayload(
                            clients = connectedClientCount,
                            tls = sslContext != null,
                            port = port,
                            timestampMs = System.currentTimeMillis()
                        )
                    )
                    writeHttpResponse(output, 200, "OK", body)
                }

                "/state" -> {
                    val queryToken = parseQueryParam(query, "token")
                    if (authToken.isNotEmpty() && queryToken != authToken) {
                        writeHttpResponse(output, 401, "Unauthorized", """{"error":"unauthorized"}""")
                        return
                    }
                    writeHttpResponse(output, 200, "OK", latestEvent.toJson())
                }

                "/nav" -> {
                    val wsKey = headers["sec-websocket-key"]
                    if (wsKey.isNullOrBlank()) {
                        writeHttpResponse(output, 400, "Bad Request", """{"error":"websocket_upgrade_required"}""")
                        return
                    }
                    handleWebSocket(socket, input, output, wsKey, query)
                }

                else -> {
                    writeHttpResponse(output, 404, "Not Found", """{"error":"not_found"}""")
                }
            }
        } catch (_: Exception) {
            // Connection closed or malformed
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun handleWebSocket(
        socket: Socket,
        input: InputStream,
        output: OutputStream,
        wsKey: String,
        query: String
    ) {
        val acceptKey = computeAcceptKey(wsKey)
        val handshake = buildString {
            append("HTTP/1.1 101 Switching Protocols\r\n")
            append("Upgrade: websocket\r\n")
            append("Connection: Upgrade\r\n")
            append("Sec-WebSocket-Accept: ").append(acceptKey).append("\r\n\r\n")
        }
        output.write(handshake.toByteArray(StandardCharsets.US_ASCII))
        output.flush()

        val queryToken = parseQueryParam(query, "token")
        val preAuth = authToken.isEmpty() || (queryToken != null && queryToken == authToken)
        val session = WsClientSession(socket, output, authenticated = preAuth)
        clients.add(session)
        if (preAuth) {
            notifyClientCount()
            session.sendText(latestEvent.toJson())
        }

        try {
            while (running.get() && !socket.isClosed) {
                val frame = readWsFrame(input) ?: break
                when (frame.opcode) {
                    0x1 -> handleTextMessage(session, String(frame.payload, StandardCharsets.UTF_8))
                    0x8 -> {
                        session.sendClose(1000, "bye")
                        break
                    }
                    0x9 -> session.sendPong(frame.payload)
                    0xA -> { /* Pong received */ }
                }
            }
        } finally {
            clients.remove(session)
            notifyClientCount()
        }
    }

    private fun handleTextMessage(session: WsClientSession, text: String) {
        val obj = runCatching { NavJson.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return
        val type = obj["type"]?.jsonPrimitive?.contentOrNull ?: return

        when (type) {
            "hello" -> {
                val suppliedToken = obj["token"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (authToken.isEmpty() || suppliedToken == authToken) {
                    val wasAuth = session.authenticated
                    session.authenticated = true
                    session.clientVersion = obj["clientVersion"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    session.clientProtocol = obj["protocolVersion"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 1
                    if (!wasAuth) {
                        notifyClientCount()
                    } else {
                        notifyClientMeta()
                    }
                    val ack = NavJson.encodeToString(
                        HelloAckPayload(
                            bridgeVersion = bridgeVersion,
                            timestampMs = System.currentTimeMillis()
                        )
                    )
                    session.sendText(ack)
                    session.sendText(latestEvent.toJson())
                } else {
                    val err = NavJson.encodeToString(AuthErrorPayload(message = "Invalid token"))
                    session.sendText(err)
                    session.sendClose(4001, "unauthorized")
                    session.closeQuietly()
                }
            }

            "ping" -> {
                if (!session.authenticated) {
                    session.sendClose(4001, "unauthorized")
                    session.closeQuietly()
                    return
                }
                val pong = NavJson.encodeToString(PongPayload(timestampMs = System.currentTimeMillis()))
                session.sendText(pong)
            }
        }
    }

    private fun notifyClientCount() {
        onClientCountChanged(connectedClientCount)
        notifyClientMeta()
    }

    private fun notifyClientMeta() {
        val active = clients.firstOrNull { it.authenticated && it.clientVersion != null }
            ?: clients.firstOrNull { it.authenticated }
        onClientMetaChanged(active?.clientVersion, active?.clientProtocol)
    }

    private fun writeHttpResponse(output: OutputStream, status: Int, reason: String, jsonBody: String) {
        val bodyBytes = jsonBody.toByteArray(StandardCharsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ").append(bodyBytes.size).append("\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(StandardCharsets.US_ASCII))
        output.write(bodyBytes)
        output.flush()
    }

    private fun readHttpLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (buf.size() == 0) null else buf.toString(StandardCharsets.UTF_8.name())
            }
            if (b == '\n'.code) {
                val bytes = buf.toByteArray()
                val len = if (prev == '\r'.code && bytes.isNotEmpty()) bytes.size - 1 else bytes.size
                return String(bytes, 0, len, StandardCharsets.UTF_8)
            }
            buf.write(b)
            prev = b
        }
    }

    private data class WsFrame(val opcode: Int, val payload: ByteArray)

    private fun readWsFrame(input: InputStream): WsFrame? {
        val b0 = input.read()
        if (b0 == -1) return null
        val b1 = input.read()
        if (b1 == -1) return null

        val opcode = b0 and 0x0F
        val masked = (b1 and 0x80) != 0
        var length = (b1 and 0x7F).toLong()

        if (length == 126L) {
            val h = input.read()
            val l = input.read()
            if (h == -1 || l == -1) return null
            length = ((h shl 8) or l).toLong()
        } else if (length == 127L) {
            length = 0L
            for (i in 0 until 8) {
                val next = input.read()
                if (next == -1) return null
                length = (length shl 8) or next.toLong()
            }
        }

        if (length < 0 || length > 1_048_576L) {
            throw IOException("Frame too large: $length")
        }

        val maskKey = if (masked) readExact(input, 4) else null
        val payload = readExact(input, length.toInt())
        if (maskKey != null) {
            for (i in payload.indices) {
                payload[i] = (payload[i].toInt() xor maskKey[i % 4].toInt()).toByte()
            }
        }
        return WsFrame(opcode, payload)
    }

    private fun readExact(input: InputStream, size: Int): ByteArray {
        val buf = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val read = input.read(buf, offset, size - offset)
            if (read == -1) throw EOFException("Unexpected EOF")
            offset += read
        }
        return buf
    }

    private fun parseQueryParam(query: String, name: String): String? {
        if (query.isEmpty()) return null
        for (pair in query.split('&')) {
            val idx = pair.indexOf('=')
            if (idx > 0 && pair.substring(0, idx) == name) {
                return URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8.name())
            }
        }
        return null
    }

    private fun computeAcceptKey(key: String): String {
        val sha1 = MessageDigest.getInstance("SHA-1")
            .digest((key + WS_GUID).toByteArray(StandardCharsets.US_ASCII))
        return Base64.getEncoder().encodeToString(sha1)
    }

    private class WsClientSession(
        private val socket: Socket,
        private val output: OutputStream,
        @Volatile var authenticated: Boolean,
        @Volatile var clientVersion: String? = null,
        @Volatile var clientProtocol: Int? = null
    ) {
        private val writeLock = Any()

        fun sendText(text: String) {
            sendFrame(0x1, text.toByteArray(StandardCharsets.UTF_8))
        }

        fun sendTextAsync(text: String) {
            runCatching { sendText(text) }.onFailure { closeQuietly() }
        }

        fun sendPong(payload: ByteArray) {
            sendFrame(0xA, payload)
        }

        fun sendClose(code: Int, reason: String) {
            val reasonBytes = reason.toByteArray(StandardCharsets.UTF_8)
            val payload = ByteArray(2 + reasonBytes.size)
            payload[0] = ((code shr 8) and 0xFF).toByte()
            payload[1] = (code and 0xFF).toByte()
            System.arraycopy(reasonBytes, 0, payload, 2, reasonBytes.size)
            runCatching { sendFrame(0x8, payload) }
        }

        private fun sendFrame(opcode: Int, payload: ByteArray) {
            synchronized(writeLock) {
                val len = payload.size
                val header = ByteArrayOutputStream(10)
                header.write(0x80 or (opcode and 0x0F))
                when {
                    len <= 125 -> header.write(len)
                    len <= 65535 -> {
                        header.write(126)
                        header.write((len shr 8) and 0xFF)
                        header.write(len and 0xFF)
                    }
                    else -> {
                        header.write(127)
                        val l = len.toLong()
                        for (shift in 56 downTo 0 step 8) {
                            header.write(((l ushr shift) and 0xFF).toInt())
                        }
                    }
                }
                output.write(header.toByteArray())
                output.write(payload)
                output.flush()
            }
        }

        fun closeQuietly() {
            runCatching { socket.close() }
        }
    }

    companion object {
        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
    }
}
