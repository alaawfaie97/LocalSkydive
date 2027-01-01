package com.localskydive.agent

import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/** Minimal local HTTP server for tests: one connection per request. */
class TinyHttpServer(private val handler: (Request) -> Reply) : AutoCloseable {

    class Request(val headers: Map<String, String>, val body: String)

    class Reply(
        val code: Int,
        val body: String = "",
        val type: String = "application/json",
        val headers: Map<String, String> = emptyMap()
    )

    private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = socket.localPort

    init {
        thread(isDaemon = true, name = "tiny-http") {
            while (!socket.isClosed) {
                val client = try {
                    socket.accept()
                } catch (_: Exception) {
                    break
                }
                client.use { serve(it) }
            }
        }
    }

    private fun serve(client: Socket) {
        val input = client.getInputStream().buffered()
        readLine(input) ?: return
        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine(input) ?: return
            if (line.isEmpty()) break
            headers[line.substringBefore(':').trim().lowercase()] = line.substringAfter(':').trim()
        }
        val length = headers["content-length"]?.toInt() ?: 0
        val reply = handler(Request(headers, String(input.readNBytes(length), Charsets.UTF_8)))
        val bytes = reply.body.toByteArray()
        val head = StringBuilder("HTTP/1.1 ${reply.code} X\r\nContent-Type: ${reply.type}\r\n")
        reply.headers.forEach { (k, v) -> head.append("$k: $v\r\n") }
        head.append("Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n")
        client.getOutputStream().apply {
            write(head.toString().toByteArray())
            write(bytes)
            flush()
        }
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(b.toChar())
        }
    }

    override fun close() = socket.close()
}
