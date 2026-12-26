package jp.co.soramitsu.testshared.network

import java.io.Closeable
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * An HTTP server on this machine that takes the first submission and drops the connection instead of answering, as a
 * service does whose reply is lost. [onAgain] answers a submission that arrives after it, [onRead] everything else.
 * Connections stay open between requests, so that a client reuses them. A submission is a POST that [isSubmission].
 */
class DroppingServer(
    private val isSubmission: (path: String, body: String) -> Boolean = { _, _ -> true },
    private val onRead: (path: String, body: String) -> Reply = { _, _ -> Reply(200, "ok") },
    private val onFirst: Reply? = null,
    private val onAgain: (body: String) -> Reply
) : Closeable {
    data class Reply(val status: Int, val body: String, val header: String? = null)

    private val server = ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"))
    private val received = CopyOnWriteArrayList<String>()
    private val reads = AtomicInteger()

    val port: Int = server.localPort
    val url = "http://127.0.0.1:$port"

    /** The body of every submission that arrived, in order. */
    val submissions: List<String> get() = received.toList()

    /** Reads answered before anything is submitted leave a connection open in the client's pool. */
    val answered: Int get() = reads.get()

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { runCatching { socket.use(::serve) } }
            }
        }
    }

    private fun serve(socket: Socket) {
        val input = socket.getInputStream().buffered()
        while (true) {
            val head = readHead(input) ?: return
            val length = head.firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }?.substringAfter(':')?.trim()?.toInt() ?: 0
            val body = String(input.readNBytes(length), Charsets.ISO_8859_1)
            val (method, path) = head.first().split(' ')
            val reply = if (method == "POST" && isSubmission(path, body)) {
                received += body
                if (received.size == 1) onFirst ?: return else onAgain(body)
            } else {
                onRead(path, body).also { reads.incrementAndGet() }
            }
            val bytes = reply.body.toByteArray()
            val header = reply.header?.let { "$it\r\n" }.orEmpty()
            socket.getOutputStream().run {
                write("HTTP/1.1 ${reply.status} Reply\r\nContent-Type: application/json\r\n${header}Content-Length: ${bytes.size}\r\n\r\n".toByteArray())
                write(bytes)
                flush()
            }
        }
    }

    private fun readHead(input: InputStream): List<String>? {
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) head.append(input.read().takeIf { it >= 0 }?.toChar() ?: return null)
        return head.trimEnd().split("\r\n")
    }

    override fun close() = server.close()
}
