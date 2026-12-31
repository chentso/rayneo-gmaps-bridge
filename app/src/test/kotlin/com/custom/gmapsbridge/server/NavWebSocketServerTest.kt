package com.custom.gmapsbridge.server

import com.custom.gmapsbridge.parser.ManeuverType
import com.custom.gmapsbridge.parser.NavEvent
import com.custom.gmapsbridge.parser.NavUpdatePayload
import com.custom.gmapsbridge.parser.TravelMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class NavWebSocketServerTest {

    private fun findFreePort(): Int = ServerSocket(0).use { it.localPort }

    private fun httpGet(port: Int, path: String): Pair<Int, String> {
        val conn = URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.connectTimeout = 3000
        conn.readTimeout = 3000
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val body = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
        conn.disconnect()
        return code to body
    }

    private fun writeMaskedTextFrame(output: OutputStream, text: String) {
        val payload = text.toByteArray(StandardCharsets.UTF_8)
        val mask = byteArrayOf(0x12, 0x34, 0x56, 0x78)
        val header = ByteArrayOutputStream()
        header.write(0x81) // FIN + text opcode
        when {
            payload.size <= 125 -> header.write(0x80 or payload.size)
            else -> {
                header.write(0x80 or 126)
                header.write((payload.size shr 8) and 0xFF)
                header.write(payload.size and 0xFF)
            }
        }
        header.write(mask)
        val masked = ByteArray(payload.size) { i -> (payload[i].toInt() xor mask[i % 4].toInt()).toByte() }
        output.write(header.toByteArray())
        output.write(masked)
        output.flush()
    }

    private fun readServerTextFrame(input: InputStream): String {
        val b0 = input.read()
        val b1 = input.read()
        require(b0 != -1 && b1 != -1) { "Unexpected EOF" }
        var len = b1 and 0x7F
        if (len == 126) {
            len = ((input.read() shl 8) or input.read())
        }
        val buf = ByteArray(len)
        var off = 0
        while (off < len) {
            val r = input.read(buf, off, len - off)
            require(r != -1) { "Unexpected EOF in payload" }
            off += r
        }
        return String(buf, StandardCharsets.UTF_8)
    }

    @Test
    fun `http endpoints enforce auth token on state and return health and 404`() {
        val port = findFreePort()
        val server = NavWebSocketServer(
            bindHost = "127.0.0.1",
            port = port,
            authToken = "secret123",
            bridgeVersion = "1.1.0"
        )
        server.start()
        try {
            val (healthCode, healthBody) = httpGet(port, "/health")
            assertEquals(200, healthCode)
            assertTrue(healthBody.contains(""""status":"ok""""))

            val (unauthCode, _) = httpGet(port, "/state")
            assertEquals(401, unauthCode)

            val (wrongTokenCode, _) = httpGet(port, "/state?token=wrong")
            assertEquals(401, wrongTokenCode)

            val (authCode, stateBody) = httpGet(port, "/state?token=secret123")
            assertEquals(200, authCode)
            assertTrue(stateBody.contains(""""type":"nav_idle""""))

            val (notFoundCode, _) = httpGet(port, "/does-not-exist")
            assertEquals(404, notFoundCode)
        } finally {
            server.stop()
        }
    }

    @Test
    fun `websocket hello handshake returns hello_ack, tracks client version, handles ping and broadcasts`() {
        val port = findFreePort()
        val metaLatch = CountDownLatch(1)
        val seenVersion = AtomicReference<String?>()
        val seenProtocol = AtomicReference<Int?>()

        val server = NavWebSocketServer(
            bindHost = "127.0.0.1",
            port = port,
            authToken = "tok42",
            bridgeVersion = "1.2.3",
            onClientMetaChanged = { ver, proto ->
                if (ver != null) {
                    seenVersion.set(ver)
                    seenProtocol.set(proto)
                    metaLatch.countDown()
                }
            }
        )
        server.start()
        try {
            Socket("127.0.0.1", port).use { sock ->
                sock.soTimeout = 3000
                val out = sock.getOutputStream()
                val inp = BufferedInputStream(sock.getInputStream())

                val req = "GET /nav HTTP/1.1\r\n" +
                    "Host: 127.0.0.1:$port\r\n" +
                    "Upgrade: websocket\r\n" +
                    "Connection: Upgrade\r\n" +
                    "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n" +
                    "Sec-WebSocket-Version: 13\r\n\r\n"
                out.write(req.toByteArray(StandardCharsets.US_ASCII))
                out.flush()

                // Read HTTP 101 headers
                val headers = StringBuilder()
                while (!headers.endsWith("\r\n\r\n")) {
                    val ch = inp.read()
                    require(ch != -1)
                    headers.append(ch.toChar())
                }
                assertTrue(headers.toString().startsWith("HTTP/1.1 101"))

                // Send hello with valid token + clientVersion + protocolVersion
                writeMaskedTextFrame(
                    out,
                    """{"type":"hello","token":"tok42","clientVersion":"1.0.0+37","protocolVersion":2}"""
                )

                val ackFrame = readServerTextFrame(inp)
                assertTrue("Expected hello_ack, got $ackFrame", ackFrame.contains(""""type":"hello_ack""""))
                assertTrue(ackFrame.contains(""""bridgeVersion":"1.2.3""""))
                assertTrue(ackFrame.contains(""""protocolVersion":2"""))

                val initialStateFrame = readServerTextFrame(inp)
                assertTrue(initialStateFrame.contains(""""type":"nav_idle""""))

                assertTrue(metaLatch.await(2, TimeUnit.SECONDS))
                assertEquals("1.0.0+37", seenVersion.get())
                assertEquals(2, seenProtocol.get())

                // Send ping -> expect pong
                writeMaskedTextFrame(out, """{"type":"ping","timestampMs":12345}""")
                val pongFrame = readServerTextFrame(inp)
                assertTrue(pongFrame.contains(""""type":"pong""""))

                // Broadcast live nav_update
                server.broadcast(
                    NavEvent.Update(
                        NavUpdatePayload(
                            timestampMs = 99999L,
                            maneuver = ManeuverType.RIGHT,
                            distanceToTurn = "300 ft",
                            primaryText = "NE 8th St",
                            secondaryText = "Keep right",
                            eta = "11:42 PM",
                            remainingTime = "10 min",
                            remainingDistance = "3.2 mi",
                            travelMode = TravelMode.DRIVING
                        )
                    )
                )
                val updateFrame = readServerTextFrame(inp)
                assertTrue(updateFrame.contains(""""type":"nav_update""""))
                assertTrue(updateFrame.contains(""""primaryText":"NE 8th St""""))
            }
        } finally {
            server.stop()
        }
    }
}
