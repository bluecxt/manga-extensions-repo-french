package eu.kanade.tachiyomi.extension.fr.japscan.capture

import android.util.Log
import eu.kanade.tachiyomi.extension.fr.japscan.CACHE_FILE_PREFIX
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Receives pages over a loopback socket instead of the JS bridge.
 *
 * The bridge only transports `String`, so a page has to be base64 encoded on the JS side and
 * copied into a Java string: ~21 ms and ~750 KB of allocations per page, of which only 3 ms is
 * actual decoding and writing. Posting the Blob straight to a local socket ships the same bytes
 * in one copy.
 *
 * The port is ephemeral and the URL carries the page index, so page order does not depend on
 * call order. Every failure is non-fatal: the reader driver falls back to the bridge.
 */
internal class PageReceiver(private val cacheDir: File) : Closeable {
    // A random suffix: two captures started in the same millisecond would otherwise write the
    // same files and overwrite each other's pages.
    private val sessionTag = "$CACHE_FILE_PREFIX${System.currentTimeMillis()}-${UUID.randomUUID()}"

    // The page fires its uploads back to back, several of them before the previous reply lands: a
    // small backlog drops connections and the pages are lost, so accept generously and serve each
    // connection on its own thread.
    private val server = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
    private val received = mutableListOf<File>()

    @Volatile
    private var running = true

    /** Called after every received page: the socket path must still feed the idle watchdog. */
    @Volatile
    var onPage: (() -> Unit)? = null

    val baseUrl: String = "http://127.0.0.1:${server.localPort}"

    private val pool = Executors.newFixedThreadPool(THREADS) { runnable ->
        Thread(runnable, "japscan-page").apply { isDaemon = true }
    }

    private val worker = Thread(
        {
            while (running) {
                try {
                    val socket = server.accept()
                    pool.execute { socket.use { readPage(it) } }
                } catch (e: Exception) {
                    if (running) Log.w(LOG_TAG, "receiver: ${e.message}")
                }
            }
        },
        "japscan-pages",
    ).apply {
        isDaemon = true
        start()
    }

    private fun readPage(socket: Socket) {
        socket.soTimeout = SOCKET_TIMEOUT_MS
        val input = socket.getInputStream().buffered()
        val requestLine = readLine(input) ?: return
        var contentLength = -1
        while (true) {
            val header = readLine(input) ?: break
            if (header.isEmpty()) break
            if (header.startsWith("Content-Length:", ignoreCase = true)) {
                contentLength = header.substringAfter(':').trim().toIntOrNull() ?: -1
            }
        }
        // A Blob body is not a "simple" request, so the browser sends a CORS preflight first;
        // answering it here is what lets the upload through.
        if (requestLine.substringBefore(' ').equals("OPTIONS", ignoreCase = true)) {
            reply(socket, 204)
            return
        }
        val index = requestLine.split(' ').getOrNull(1)?.substringAfterLast('/')?.toIntOrNull()
        if (index == null || contentLength <= 0) {
            reply(socket, 400)
            return
        }
        val file = File(cacheDir, "$sessionTag-$index.bin")
        FileOutputStream(file).use { out -> copyExactly(input, out, contentLength) }
        synchronized(received) { received.add(file) }
        onPage?.invoke()
        reply(socket, 204)
    }

    // One buffer per connection thread: the receiver serves several sockets at once, and a shared
    // buffer would interleave their bytes into each other's pages.
    private val copyBuffer = ThreadLocal<ByteArray>()

    private fun copyExactly(input: InputStream, out: OutputStream, length: Int) {
        var buffer = copyBuffer.get()
        if (buffer == null) {
            buffer = ByteArray(COPY_BUFFER)
            copyBuffer.set(buffer)
        }

        var remaining = length
        while (remaining > 0) {
            val read = input.read(buffer, 0, minOf(buffer.size, remaining))
            if (read < 0) return
            out.write(buffer, 0, read)
            remaining -= read
        }
    }

    private fun readLine(input: InputStream): String? {
        val line = ByteArrayOutputStream(256)
        while (true) {
            val byte = input.read()
            if (byte < 0) return if (line.size() == 0) null else line.toString("ISO-8859-1")
            if (byte == '\n'.code) return line.toString("ISO-8859-1").removeSuffix("\r")
            line.write(byte)
            if (line.size() > MAX_HEADER_LINE) return null
        }
    }

    private fun reply(socket: Socket, code: Int) {
        runCatching {
            val reason = if (code == 204) "No Content" else "Bad Request"
            socket.getOutputStream().apply {
                write(
                    (
                        "HTTP/1.1 $code $reason\r\n" +
                            "Access-Control-Allow-Origin: *\r\n" +
                            "Access-Control-Allow-Methods: POST, OPTIONS\r\n" +
                            "Access-Control-Allow-Headers: *\r\n" +
                            // Without this the browser re-asks before every page, turning each
                            // upload into two round trips.
                            "Access-Control-Max-Age: 86400\r\n" +
                            "Content-Length: 0\r\n" +
                            "Connection: close\r\n\r\n"
                        ).toByteArray(),
                )
                flush()
            }
        }
    }

    /** Drops every page received so far, so a retry starts from a clean slate. */
    fun clear() {
        synchronized(received) {
            received.forEach { runCatching { it.delete() } }
            received.clear()
        }
    }

    /** Received files in page order, with a byte-identical repeat of another page dropped. */
    fun snapshot(): List<String> {
        val ordered = synchronized(received) {
            received.sortedBy { it.name.substringAfterLast('-').substringBefore('.').toIntOrNull() ?: 0 }
        }
        val paths = ArrayList<String>(ordered.size)
        val seen = HashMap<String, File>(ordered.size)
        for (file in ordered) {
            val key = fingerprint(file)
            val first = key?.let(seen::get)
            if (first != null) {
                Log.d(LOG_TAG, "receiver: dropped ${file.name}, duplicate of ${first.name}")
                file.delete()
                continue
            }
            if (key != null) seen[key] = file
            paths.add(file.absolutePath)
        }
        return paths
    }

    // Size plus the first and last 64 KiB: a byte-identical page matches on all three, while two
    // real pages of a chapter differ in at least one of them. Reading whole files would cost
    // 250 MB on a 165-page chapter.
    private fun fingerprint(file: File): String? = runCatching {
        val length = file.length()
        if (length <= 0L) return@runCatching null
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(DUPLICATE_SAMPLE)
        file.inputStream().use { input ->
            val read = input.read(buffer)
            if (read > 0) digest.update(buffer, 0, read)
        }
        if (length > 2L * DUPLICATE_SAMPLE) {
            java.io.RandomAccessFile(file, "r").use { random ->
                random.seek(length - DUPLICATE_SAMPLE)
                val read = random.read(buffer)
                if (read > 0) digest.update(buffer, 0, read)
            }
        }
        length.toString() + ":" + digest.digest().joinToString("") { "%02x".format(it) }
    }.getOrNull()

    override fun close() {
        running = false
        runCatching { server.close() }
        pool.shutdownNow()
    }

    private companion object {
        const val LOG_TAG = "JapscanReader"
        const val SOCKET_TIMEOUT_MS = 10_000
        const val MAX_HEADER_LINE = 8 * 1024
        const val DUPLICATE_SAMPLE = 64 * 1024
        const val COPY_BUFFER = 64 * 1024

        /** Connections served at once: the page runs several uploads in flight. */
        const val THREADS = 8
    }
}
