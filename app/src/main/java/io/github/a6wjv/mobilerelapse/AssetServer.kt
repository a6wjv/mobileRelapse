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

/**
 * A small web server that hands out the files bundled in the app's assets
 * folder. It copies what the project's serve.py does: "/" serves index.html,
 * the folders /src/, /offsets/ and /payloads/ are served, and any other
 * address is redirected to "/".
 *
 * The listener factory lets the same code serve HTTPS on port 443 as well as
 * plain HTTP on port 80.
 */
class AssetServer(
    private val assets: AssetManager,
    private val log: (String) -> Unit,
    private val listenerFactory: (Int) -> ServerSocket = { port -> ServerSocket(port) },
) {
    private val clients: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
    private val workers = Executors.newCachedThreadPool()
    private var listener: ServerSocket? = null

    /** The port being listened on. Only meaningful after [start] succeeds. */
    var port = 0
        private set

    /** Tries each port in order and listens on the first one that is free. */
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
                log("Listening on port $candidate")
                Thread({ acceptConnections() }, "server-accept-$candidate").start()
                return
            } catch (e: IOException) {
                closeQuietly(socket)
                failure = e
            }
        }
        throw failure ?: IOException("No port given")
    }

    /** Stops listening and closes every open connection. */
    fun stop() {
        val socket = listener
        listener = null
        socket?.close()
        workers.shutdownNow()
        clients.forEach { closeQuietly(it) }
        clients.clear()
    }

    private fun acceptConnections() {
        val server = listener ?: return
        while (!server.isClosed) {
            val socket = try {
                server.accept()
            } catch (e: IOException) {
                if (server.isClosed) return
                log("Could not accept a connection: ${e.message}")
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
                // The server stopped between accepting the connection and queuing it.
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

            // First line, for example "GET /src/main.js HTTP/1.1".
            val first = reader.readLine() ?: return
            // The page only sends plain requests without a body, so the
            // remaining header lines can be skipped.
            var lines = 0
            while (lines++ < MAX_HEADERS && !reader.readLine().isNullOrEmpty()) {
                // Skip one header line.
            }

            val parts = first.split(' ')
            if (parts.size < 2) {
                respond(out, "GET", "400 Bad Request", emptyList(), "text/plain", "Bad request".toByteArray())
                return
            }
            answer(socket, out, parts[0], parts[1])
        } catch (e: SocketTimeoutException) {
            // Browsers sometimes open a connection and never use it.
        } catch (e: IOException) {
            if (listener != null) log("Request failed: $e")
        } finally {
            clients.remove(socket)
            closeQuietly(socket)
        }
    }

    private fun answer(socket: Socket, out: OutputStream, method: String, url: String) {
        // main.js asks for the offsets file with "?v=<timestamp>" appended to
        // defeat caching. Only the file name matters here.
        val path = url.substringBefore('?')
        val peer = socket.inetAddress?.hostAddress?.removePrefix("::ffff:") ?: "?"

        if (!isServed(path)) {
            log("$peer $method $path -> redirected to /")
            respond(out, method, "302 Found", listOf("Location: /"), "text/plain", ByteArray(0))
            return
        }

        val file = if (path == "/") "index.html" else path.removePrefix("/")
        val bytes = try {
            assets.open(file).use { it.readBytes() }
        } catch (e: IOException) {
            log("$peer $method $path -> not found")
            respond(out, method, "404 Not Found", emptyList(), "text/plain", "Not found: $path".toByteArray())
            return
        }

        log("$peer $method $path -> ${bytes.size} bytes")
        respond(out, method, "200 OK", emptyList(), contentTypeFor(file), bytes)
    }

    private fun respond(
        out: OutputStream,
        method: String,
        status: String,
        extraHeaders: List<String>,
        type: String,
        body: ByteArray,
    ) {
        val head = buildString {
            append("HTTP/1.1 ").append(status).append("\r\n")
            append("Connection: close\r\n")
            // serve.py sends this too, so the PS5 always fetches a fresh copy.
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

    /** Only these addresses hand out files. Anything else is redirected. */
    private fun isServed(path: String): Boolean {
        if (path == "/" || path == "/index.html") return true
        if (path.contains("..")) return false
        return path.startsWith("/src/") ||
            path.startsWith("/offsets/") ||
            path.startsWith("/payloads/")
    }

    /**
     * Browsers refuse to run a module script unless it arrives labelled as
     * JavaScript, so the type has to be right for every .js file.
     */
    private fun contentTypeFor(file: String): String =
        when (file.substringAfterLast('.', "")) {
            "html" -> "text/html; charset=utf-8"
            "js" -> "text/javascript; charset=utf-8"
            "css" -> "text/css; charset=utf-8"
            "json" -> "application/json; charset=utf-8"
            else -> "application/octet-stream"
        }

    private fun closeQuietly(socket: ServerSocket) {
        try {
            socket.close()
        } catch (e: IOException) {
            // Nothing left to do with a socket that will not close.
        }
    }

    private fun closeQuietly(socket: Socket) {
        try {
            socket.close()
        } catch (e: IOException) {
            // Nothing left to do with a socket that will not close.
        }
    }

    private companion object {
        /** Give up on a connection that goes quiet for this long. */
        const val SOCKET_TIMEOUT_MS = 15_000
        const val MAX_HEADERS = 100
    }
}
