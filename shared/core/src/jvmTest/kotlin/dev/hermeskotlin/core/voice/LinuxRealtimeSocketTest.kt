package dev.hermeskotlin.core.voice

import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** OkHttp's socket against a minimal local WebSocket server: the upgrade, text both ways and the close. */
class LinuxRealtimeSocketTest {
    @Test fun upgradeCarriesBothSubprotocolsAndTextFramesFlowBothWays() {
        val token = "ek_synthetic.Secret-123"
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val request = CompletableFuture<List<String>>()
            val fromClient = CompletableFuture<String>()
            val closeCode = CompletableFuture<Int>()
            thread(isDaemon = true) {
                server.accept().use { connection ->
                    val input = DataInputStream(connection.getInputStream())
                    val lines = generateSequence { readLine(input) }.takeWhile { it.isNotEmpty() }.toList()
                    request.complete(lines)
                    val key = lines.first { it.startsWith("Sec-WebSocket-Key:", ignoreCase = true) }.substringAfter(':').trim()
                    val accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                        .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()))
                    val out = connection.getOutputStream()
                    out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                        "Sec-WebSocket-Accept: $accept\r\nSec-WebSocket-Protocol: realtime\r\n\r\n").toByteArray())
                    frame(out, 0x1, """{"type":"session.created"}""".toByteArray())
                    val (opcode, payload) = readFrame(input)
                    if (opcode == 0x1) fromClient.complete(payload.decodeToString())
                    // Server-initiated normal close, as at the service's time limit.
                    frame(out, 0x8, byteArrayOf(0x03, 0xE8.toByte()) + "Max call duration exceeded".toByteArray())
                    closeCode.complete(readFrame(input).let { (op, body) -> if (op == 0x8 && body.size >= 2) ((body[0].toInt() and 255) shl 8) or (body[1].toInt() and 255) else -1 })
                }
            }
            val events = LinkedBlockingQueue<String>()
            val socket = LinuxRealtimeOkHttpSockets.open("ws://127.0.0.1:${server.localPort}/v1/convai/realtime", listOf("realtime", "openai-insecure-api-key.$token"),
                object : LinuxRealtimeSocketListener {
                    override fun opened() { events += "opened" }
                    override fun text(text: String) { events += "text $text" }
                    override fun binary() { events += "binary" }
                    override fun closed(code: Int, reason: String) { events += "closed $code $reason" }
                    override fun failed(failure: Throwable, status: Int?) { events += "failed $status" }
                })
            val lines = request.get(5, TimeUnit.SECONDS)
            assertTrue(lines.first().startsWith("GET /v1/convai/realtime "), lines.first())
            assertFalse(lines.first().contains(token))
            assertEquals("realtime, openai-insecure-api-key.$token",
                lines.first { it.startsWith("Sec-WebSocket-Protocol:", ignoreCase = true) }.substringAfter(':').trim())
            assertEquals("opened", events.poll(5, TimeUnit.SECONDS))
            assertEquals("""text {"type":"session.created"}""", events.poll(5, TimeUnit.SECONDS))
            val keepAlive = """{"type":"input_audio_buffer.append","audio":""}"""
            assertTrue(socket.send(keepAlive))
            assertEquals(keepAlive, fromClient.get(5, TimeUnit.SECONDS))
            assertEquals("closed 1000 Max call duration exceeded", events.poll(5, TimeUnit.SECONDS))
            assertEquals(1000, closeCode.get(5, TimeUnit.SECONDS))
        }
    }

    @Test fun aRefusedUpgradeReportsItsStatus() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            thread(isDaemon = true) {
                server.accept().use { connection ->
                    val input = DataInputStream(connection.getInputStream())
                    do { val line = readLine(input).orEmpty() } while (line.isNotEmpty())
                    connection.getOutputStream().write("HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                }
            }
            val failed = CompletableFuture<Int?>()
            LinuxRealtimeOkHttpSockets.open("ws://127.0.0.1:${server.localPort}/", listOf("realtime", "openai-insecure-api-key.t"), object : LinuxRealtimeSocketListener {
                override fun opened() = Unit
                override fun text(text: String) = Unit
                override fun binary() = Unit
                override fun closed(code: Int, reason: String) = Unit
                override fun failed(failure: Throwable, status: Int?) { failed.complete(status) }
            })
            assertEquals(401, failed.get(5, TimeUnit.SECONDS))
        }
    }

    private fun readLine(input: DataInputStream): String? {
        val line = StringBuilder()
        while (true) {
            val byte = input.read()
            if (byte < 0) return if (line.isEmpty()) null else line.toString()
            if (byte == '\n'.code) return line.toString().removeSuffix("\r")
            line.append(byte.toChar())
        }
    }

    /** An unmasked server frame (payloads under 126 bytes). */
    private fun frame(out: OutputStream, opcode: Int, payload: ByteArray) {
        out.write(byteArrayOf((0x80 or opcode).toByte(), payload.size.toByte()) + payload)
        out.flush()
    }

    /** A masked client frame. */
    private fun readFrame(input: DataInputStream): Pair<Int, ByteArray> {
        val opcode = input.readUnsignedByte() and 0x0F
        var length = (input.readUnsignedByte() and 0x7F).toLong()
        if (length == 126L) length = input.readUnsignedShort().toLong() else if (length == 127L) length = input.readLong()
        val mask = ByteArray(4).also(input::readFully)
        val payload = ByteArray(length.toInt()).also(input::readFully)
        for (index in payload.indices) payload[index] = (payload[index].toInt() xor mask[index % 4].toInt()).toByte()
        return opcode to payload
    }
}
