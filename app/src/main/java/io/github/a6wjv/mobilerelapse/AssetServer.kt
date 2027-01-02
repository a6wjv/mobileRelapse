package io.github.a6wjv.mobilerelapse

import android.content.res.AssetManager
import java.io.IOException
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger

class AssetServer(
    private val assets: AssetManager,
    private val log: (String) -> Unit,
    private val listenerFactory: (Int) -> ServerSocket = { port -> ServerSocket(port) },
    private val label: String = "HTTP",
) {
    private val clients: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
    private val workers = Executors.newCachedThreadPool()
    private var listener: ServerSocket? = null
    private val requestCounts = ConcurrentHashMap<String, AtomicInteger>()
    private val distinctPaths: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val softErrors = AtomicInteger(0)
    private val totalRequests = AtomicInteger(0)

    var port = 0
        private set

    @Throws(IOException::class)
    fun start(ports: IntArray) {
        var failure: IOException? = null
        for (candidate in ports) {
            val socket = try {
                listenerFactory(candidate)
            } catch (e: IOException) {
                failure = e
                null
            } ?: continue
            try {
                socket.soTimeout = 0
                socket.reuseAddress = true
                listener = socket
                port = candidate
                val refused = failure
                if (candidate != ports.first() && refused != null) {
                    log("$label: port ${ports.first()} was refused (${describe(refused)}); using $candidate")
                }
                Thread({ acceptConnections() }, "server-accept-$candidate").start()
                return
            } catch (e: IOException) {
                closeQuietly(socket)
                failure = e
            }
        }
        throw failure ?: IOException("No port given")
    }

    fun stop() {
        val socket = listener
        listener = null
        socket?.close()
        workers.shutdownNow()
        clients.forEach { closeQuietly(it) }
        clients.clear()
        if (totalRequests.get() > 0) {
            log("$label stopped: ${totalRequests.get()} requests, ${distinctPaths.size} distinct paths")
        }
    }

    private fun acceptConnections() {
        val server = listener ?: return
        while (!server.isClosed) {
            val socket = try {
                server.accept()
            } catch (e: IOException) {
                if (server.isClosed) return
                logSoftError("Could not accept a connection: ${describe(e)}")
                try {
                    Thread.sleep(100)
                } catch (e: InterruptedException) {
                    return
                }
                continue
            }
            clients.add(socket)
            try {
                workers.execute { serve(socket) }
            } catch (e: RejectedExecutionException) {
                clients.remove(socket)
                closeQuietly(socket)
                return
            }
        }
    }

    private fun serve(socket: Socket) {
        try {
            socket.soTimeout = SOCKET_TIMEOUT_MS
            socket.tcpNoDelay = true
            val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
            val out = socket.getOutputStream()
            val first = reader.readLine() ?: return
            var lines = 0
            while (lines++ < MAX_HEADERS && !reader.readLine().isNullOrEmpty()) {
            }
            val parts = first.split(' ')
            if (parts.size < 2) {
                respond(out, "GET", "400 Bad Request", emptyList(), "text/plain", "Bad request".toByteArray())
                return
            }
            answer(socket, out, parts[0], parts[1])
        } catch (e: SocketTimeoutException) {
        } catch (e: IOException) {
            if (listener != null) logSoftError("Request failed: ${describe(e)}")
        } finally {
            clients.remove(socket)
            closeQuietly(socket)
        }
    }

    private fun answer(socket: Socket, out: OutputStream, method: String, url: String) {
        val path = url.substringBefore('?')
        val peer = socket.inetAddress?.hostAddress?.removePrefix("::ffff:") ?: "?"
        if (!isServed(path)) {
            logRequest(peer, method, path, " -> redirected to /", servedFile = false)
            respond(out, method, "302 Found", listOf("Location: /"), "text/plain", ByteArray(0))
            return
        }
        val file = if (path == "/") "index.html" else path.removePrefix("/")
        val bytes = try {
            assets.open(file).use { it.readBytes() }
        } catch (e: IOException) {
            logRequest(peer, method, path, " -> not found", servedFile = false)
            respond(out, method, "404 Not Found", emptyList(), "text/plain", "Not found: $path".toByteArray())
            return
        }
        logRequest(peer, method, path, " -> ${bytes.size} bytes", servedFile = true)
        respond(out, method, "200 OK", emptyList(), contentTypeFor(file), bytes)
    }

    private fun logRequest(peer: String, method: String, path: String, outcome: String, servedFile: Boolean) {
        totalRequests.incrementAndGet()
        if (servedFile) distinctPaths.add(path)
        val key = "$peer|$method|$path|$outcome"
        val count = requestCounts.computeIfAbsent(key) { AtomicInteger(0) }.incrementAndGet()
        val every = if (servedFile) 10 else 20
        if (count == 1 || count % every == 0) {
            val suffix = if (count == 1) "" else " (#$count)"
            log("$peer $method $path$outcome$suffix")
        }
    }

    private fun logSoftError(message: String) {
        val count = softErrors.incrementAndGet()
        if (count <= MAX_LOGGED_SOFT_ERRORS || count % SOFT_ERROR_REPORT_EVERY == 0) {
            log("$message (#$count)")
        }
    }

    private fun respond(out: OutputStream, method: String, status: String, extraHeaders: List<String>, type: String, body: ByteArray) {
        val head = buildString {
            append("HTTP/1.1 ").append(status).append("\r\n")
            append("Connection: close\r\n")
            append("Cache-Control: no-store\r\n")
            append("Content-Type: ").append(type).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            for (header in extraHeaders) append(header).append("\r\n")
            append("\r\n")
        }
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        if (method != "HEAD") out.write(body)
        out.flush()
    }

    private fun isServed(path: String): Boolean {
        if (path == "/" || path == "/index.html") return true
        if (path.contains("..")) return false
        if (path.startsWith("/src/") || path.startsWith("/offsets/") ||
            path.startsWith("/payloads/") || path.startsWith("/vendor/") ||
            path.startsWith("/shared/") || path.startsWith("/licenses/")) return true
        return ROOT_FILE.matches(path)
    }

    private fun contentTypeFor(file: String): String =
        when (file.substringAfterLast('.', "")) {
            "html" -> "text/html; charset=utf-8"
            "js" -> "text/javascript; charset=utf-8"
            "css" -> "text/css; charset=utf-8"
            "json" -> "application/json; charset=utf-8"
            "txt", "md" -> "text/plain; charset=utf-8"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            "ico" -> "image/x-icon"
            else -> "application/octet-stream"
        }

    private fun describe(e: Throwable): String = e.message ?: e.javaClass.simpleName

    private fun closeQuietly(socket: ServerSocket) {
        try { socket.close() } catch (e: IOException) {}
    }

    private fun closeQuietly(socket: Socket) {
        try { socket.close() } catch (e: IOException) {}
    }

    private companion object {
        const val SOCKET_TIMEOUT_MS = 15_000
        const val MAX_HEADERS = 100
        const val MAX_LOGGED_SOFT_ERRORS = 5
        const val SOFT_ERROR_REPORT_EVERY = 50
        val ROOT_FILE = Regex("^/[A-Za-z0-9._+-]+\\.(?:html|css|js|json|txt|md|elf|bin|svg|png|ico)$")
    }
}