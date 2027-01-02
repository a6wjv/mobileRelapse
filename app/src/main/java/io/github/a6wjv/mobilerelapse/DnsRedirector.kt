package io.github.a6wjv.mobilerelapse

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger

class DnsRedirector(
    private val ownAddress: InetAddress,
    private val log: (String) -> Unit,
    private val upstream: String = "8.8.8.8",
) {
    private var listener: DatagramSocket? = null
    private var resolver: DatagramSocket? = null
    private val workers = Executors.newFixedThreadPool(4)
    private val seenClients: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val seenQuestions: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val forwardErrors = AtomicInteger(0)
    private val quietReplies = AtomicInteger(0)

    @Throws(IOException::class)
    fun start(port: Int) {
        val reasons = mutableListOf<String>()
        for (address in bindAddresses()) {
            var server: DatagramSocket? = null
            var forwarder: DatagramSocket? = null
            try {
                server = DatagramSocket(null)
                server.reuseAddress = true
                server.receiveBufferSize = RECEIVE_BUFFER_BYTES
                server.bind(InetSocketAddress(address, port))
                forwarder = DatagramSocket()
                forwarder.connect(InetAddress.getByName(upstream), 53)
                forwarder.soTimeout = UPSTREAM_TIMEOUT_MS
            } catch (e: IOException) {
                forwarder?.close()
                server?.close()
                reasons.add("$address: ${e.message ?: e.javaClass.simpleName}")
                continue
            }
            listener = server
            resolver = forwarder
            Thread({ run() }, "dns-accept").start()
            return
        }
        throw IOException(reasons.joinToString("; ").ifEmpty { "DNS port $port could not be opened" })
    }

    fun stop() {
        listener?.close()
        listener = null
        resolver?.close()
        resolver = null
        workers.shutdownNow()
    }

    private fun bindAddresses(): List<InetAddress> {
        val result = mutableListOf<InetAddress>()
        result.add(InetAddress.getByName("0.0.0.0"))
        if (!ownAddress.isAnyLocalAddress) result.add(ownAddress)
        return result
    }

    private fun run() {
        val server = listener ?: return
        val buffer = ByteArray(BUFFER_BYTES)
        var errors = 0
        while (!server.isClosed) {
            val packet = try {
                val p = DatagramPacket(buffer, buffer.size)
                server.receive(p)
                p
            } catch (e: IOException) {
                if (server.isClosed) return
                if (errors++ < MAX_RECEIVE_ERRORS) log("DNS receive error: ${e.message ?: e.javaClass.simpleName}")
                continue
            }
            val query = ByteArray(packet.length)
            System.arraycopy(buffer, 0, query, 0, packet.length)
            val client = InetSocketAddress(packet.address, packet.port)
            val clientIp = packet.address?.hostAddress ?: "?"
            if (seenClients.add(clientIp)) log("DNS client $clientIp")
            try {
                workers.execute { serve(server, client, query) }
            } catch (e: RejectedExecutionException) {
                return
            }
        }
    }

    private fun serve(server: DatagramSocket, client: InetSocketAddress, query: ByteArray) {
        val reply = synchronized(this) { answer(query) }
        if (reply == null) {
            logQuietly("DNS query from ${client.address} was not answered")
            return
        }
        if (server.isClosed) return
        try {
            server.send(DatagramPacket(reply, reply.size, client))
        } catch (e: IOException) {
            logQuietly("DNS reply failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun logQuietly(message: String) {
        val count = quietReplies.incrementAndGet()
        if (count <= MAX_LOGGED_QUIET || count % 50 == 0) log("$message (#$count)")
    }

    private fun answer(query: ByteArray): ByteArray? {
        if (query.size < HEADER_BYTES) return null
        if ((query[2].toInt() and 0x80) != 0) return null
        val q = parseQuestion(query) ?: return null
        if (isGuideHost(q.name)) {
            if (seenQuestions.add("answer:${q.name}:${q.type}")) {
                val kind = if (q.type == TYPE_A) "A" else "type ${q.type}"
                log("DNS answer ${q.name} ($kind) -> ${ownAddress.hostAddress}")
            }
            val answers = if (q.type == TYPE_A) listOf(aRecord(ownAddress.address)) else emptyList()
            return okResponse(query, q.end, answers)
        }
        if (seenQuestions.add("forward:${q.name}:${q.type}")) {
            log("DNS forward ${q.name} (type ${q.type})")
        }
        return forward(query)
    }

    private fun isGuideHost(name: String): Boolean =
        name.lowercase().let { n -> n.endsWith("playstation.net") || n.endsWith("playstation.com") }

    private fun forward(query: ByteArray): ByteArray? {
        val upstreamSocket = resolver ?: return null
        val id = read16(query, 0)
        try {
            upstreamSocket.send(DatagramPacket(query, query.size))
            for (attempt in 0 until FORWARD_ATTEMPTS) {
                val buffer = ByteArray(BUFFER_BYTES)
                val packet = DatagramPacket(buffer, buffer.size)
                upstreamSocket.receive(packet)
                if (packet.length >= HEADER_BYTES && read16(buffer, 0) == id) {
                    return buffer.copyOfRange(0, packet.length)
                }
            }
            return null
        } catch (e: IOException) {
            val count = forwardErrors.incrementAndGet()
            if (count <= MAX_LOGGED_QUIET || count % 50 == 0) {
                log("DNS forward failed: ${e.message ?: e.javaClass.simpleName} (#$count)")
            }
            return null
        }
    }

    private fun parseQuestion(query: ByteArray): Question? {
        var offset = HEADER_BYTES
        val labels = StringBuilder()
        while (true) {
            if (offset >= query.size) return null
            val length = query[offset].toInt() and 0xff
            if (length == 0) {
                offset += 1
                break
            }
            if ((length and 0xc0) != 0) return null
            val next = offset + 1 + length
            if (next > query.size) return null
            for (i in offset + 1 until next) labels.append((query[i].toInt() and 0xff).toChar())
            labels.append('.')
            offset = next
        }
        if (offset + 4 > query.size) return null
        val type = read16(query, offset)
        val qclass = read16(query, offset + 2)
        if (qclass != CLASS_IN) return null
        val name = labels.substring(0, labels.length - 1)
        return Question(name, type, offset + 4)
    }

    private fun okResponse(query: ByteArray, questionEnd: Int, answers: List<ResourceRecord>): ByteArray? {
        if (answers.size > 0xffff) return null
        val out = ByteArrayOutputStream(512)
        write16(out, read16(query, 0))
        write16(out, REPLY_FLAGS)
        write16(out, 1)
        write16(out, answers.size)
        write16(out, 0)
        write16(out, 0)
        out.write(query, HEADER_BYTES, questionEnd - HEADER_BYTES)
        for (answer in answers) {
            write16(out, 0xC00C)
            write16(out, answer.type)
            write16(out, CLASS_IN)
            write32(out, answer.ttl)
            write16(out, answer.data.size)
            out.write(answer.data)
        }
        out.flush()
        return out.toByteArray()
    }

    private fun aRecord(ip: ByteArray): ResourceRecord = ResourceRecord(TYPE_A, TTL_SECONDS, ip)

    private fun read16(d: ByteArray, offset: Int): Int =
        ((d[offset].toInt() and 0xff) shl 8) or (d[offset + 1].toInt() and 0xff)

    private fun write16(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 8) and 0xff)
        out.write(value and 0xff)
    }

    private fun write32(out: ByteArrayOutputStream, value: Int) {
        write16(out, value ushr 16)
        write16(out, value)
    }

    private class Question(val name: String, val type: Int, val end: Int)
    private class ResourceRecord(val type: Int, val ttl: Int, val data: ByteArray)

    private companion object {
        const val CLASS_IN = 1
        const val TYPE_A = 1
        const val UPSTREAM_TIMEOUT_MS = 4_000
        const val FORWARD_ATTEMPTS = 3
        const val HEADER_BYTES = 12
        const val REPLY_FLAGS = 0x8580
        const val TTL_SECONDS = 60
        const val BUFFER_BYTES = 4096
        const val RECEIVE_BUFFER_BYTES = 1_048_576
        const val MAX_RECEIVE_ERRORS = 5
        const val MAX_LOGGED_QUIET = 5
    }
}
