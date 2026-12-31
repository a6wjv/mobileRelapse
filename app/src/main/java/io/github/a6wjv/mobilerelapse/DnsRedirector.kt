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

/**
 * A tiny DNS server. The names the console's User Guide is served from are
 * answered with this phone's own address, so the console's browser lands on
 * the exploit page instead of Sony's guide. Every other name is forwarded to
 * a public resolver so the console keeps its normal internet access.
 */
class DnsRedirector(
    private val ownAddress: InetAddress,
    private val log: (String) -> Unit,
    private val upstream: String = "8.8.8.8",
) {
    private var listener: DatagramSocket? = null
    private var resolver: DatagramSocket? = null
    private val workers = Executors.newFixedThreadPool(4)
    private val seenNames: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * Starts listening on the given port. The standard DNS port is 53.
     *
     * The wildcard address is tried first, with the port reuse setting on.
     * That is the setup of the two runs in which port 53 opened on this phone.
     * Every address that is refused is written to the log.
     */
    @Throws(IOException::class)
    fun start(port: Int) {
        var failure: IOException? = null
        for (address in bindAddresses()) {
            var server: DatagramSocket? = null
            var forwarder: DatagramSocket? = null
            try {
                server = DatagramSocket(null)
                server.reuseAddress = true
                // A larger receive buffer, so a burst of questions is not dropped.
                server.receiveBufferSize = RECEIVE_BUFFER_BYTES
                server.bind(InetSocketAddress(address, port))
                log("DNS socket bound to ${server.localSocketAddress}")

                forwarder = DatagramSocket()
                forwarder.connect(InetAddress.getByName(upstream), 53)
                forwarder.soTimeout = UPSTREAM_TIMEOUT_MS
            } catch (e: IOException) {
                forwarder?.close()
                server?.close()
                log("Port $port on $address was refused: ${e.message}")
                failure = e
                continue
            }
            // The port is open. One listener and one resolver are kept, and
            // both are closed by stop().
            listener = server
            resolver = forwarder
            Thread({ run() }, "dns-accept").start()
            return
        }
        val reason = failure
        if (reason != null) throw reason
        throw IOException("DNS port $port could not be opened")
    }

    /** Stops listening and closes the resolver socket. */
    fun stop() {
        listener?.close()
        listener = null
        resolver?.close()
        resolver = null
        workers.shutdownNow()
    }

    /** The addresses to try when opening the port, in order. */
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
                // A dropped or malformed packet. Reported a few times, so a
                // flood does not fill the log.
                if (errors++ < MAX_RECEIVE_ERRORS) log("DNS receive error: ${e.message}")
                continue
            }
            val query = ByteArray(packet.length)
            System.arraycopy(buffer, 0, query, 0, packet.length)
            val client = InetSocketAddress(packet.address, packet.port)
            // Report every packet, so a request that is not understood shows up
            // in the log instead of disappearing.
            log("DNS packet from ${client.address}:${client.port}, ${query.size} bytes")
            try {
                workers.execute { serve(server, client, query) }
            } catch (e: RejectedExecutionException) {
                return
            }
        }
    }

    private fun serve(server: DatagramSocket, client: InetSocketAddress, query: ByteArray) {
        // One thread at a time, because the resolver socket is shared and its
        // reply could otherwise be read as the answer to another question.
        val reply = synchronized(this) { answer(query) }
        if (reply == null) {
            log("DNS packet from ${client.address} was not answered")
            return
        }
        if (server.isClosed) return
        try {
            server.send(DatagramPacket(reply, reply.size, client))
            log("DNS replied to ${client.address} (${reply.size} bytes)")
        } catch (e: IOException) {
            log("DNS reply failed: ${e.message}")
        }
    }

    private fun answer(query: ByteArray): ByteArray? {
        if (query.size < HEADER_BYTES) return null
        // QR bit set means a response, not a question.
        if ((query[2].toInt() and 0x80) != 0) return null
        val q = parseQuestion(query) ?: return null
        if (seenNames.add(q.name)) log("DNS asked for ${q.name}")
        if (!isGuideHost(q.name)) return forward(query)
        if (seenNames.add("${q.type} ${q.name}")) {
            log("DNS answering ${q.name} with this phone's address")
        }
        // Only address lookups get an answer. Other record types get an empty
        // reply, which tells the console there is nothing of that kind.
        val answers = if (q.type == TYPE_A) listOf(aRecord(ownAddress.address)) else emptyList()
        return okResponse(query, q.end, answers)
    }

    /** Names the console's User Guide is served from, answered with this phone. */
    private fun isGuideHost(name: String): Boolean =
        name.lowercase().let { n ->
            n.endsWith("playstation.net") || n.endsWith("playstation.com")
        }

    /**
     * Sends the question to the public resolver and returns that resolver's
     * reply. The socket is shared, so the reply is matched to the question by
     * the console's own ID.
     */
    private fun forward(query: ByteArray): ByteArray? {
        val upstreamSocket = resolver ?: return null
        val id = read16(query, 0)
        try {
            upstreamSocket.send(DatagramPacket(query, query.size))
            // The resolver's reply may take the place of an earlier one, so
            // replies are read until one matches this question.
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
            log("DNS forward failed: ${e.message}")
            return null
        }
    }

    /**
     * Reads the one question a query starts with. Every label of the name is
     * kept with its dot, so the name reads the way it was asked. Returns null
     * for a query this server does not understand. [Question.end] is where the
     * question stops, which is where anything added after it begins.
     */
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
            for (i in offset + 1 until next) {
                labels.append((query[i].toInt() and 0xff).toChar())
            }
            // A label is written as its text followed by a dot.
            labels.append('.')
            offset = next
        }
        if (offset + 4 > query.size) return null
        val type = read16(query, offset)
        val qclass = read16(query, offset + 2)
        if (qclass != CLASS_IN) return null
        // The last dot belongs to the root of the name and is not part of it.
        val name = labels.substring(0, labels.length - 1)
        return Question(name, type, offset + 4)
    }

    /**
     * Builds a reply that repeats the question and carries the given records.
     * [questionEnd] is where the question stops inside the query, so anything
     * the console added after it is left out of the reply.
     */
    private fun okResponse(
        query: ByteArray,
        questionEnd: Int,
        answers: List<ResourceRecord>,
    ): ByteArray? {
        if (answers.size > 0xffff) return null
        val out = ByteArrayOutputStream(512)
        // The 12-byte header: the console's own ID, the reply flags, and the
        // number of entries in each section that follows.
        write16(out, read16(query, 0))
        write16(out, REPLY_FLAGS)
        write16(out, 1)
        write16(out, answers.size)
        write16(out, 0)
        write16(out, 0)
        out.write(query, HEADER_BYTES, questionEnd - HEADER_BYTES)
        for (answer in answers) {
            // A pointer back to the name in the question saves repeating it.
            write16(out, 0xC00C)
            write16(out, answer.type)
            write16(out, CLASS_IN)
            write32(out, answer.ttl)
            // The length of the record's data, as a 16-bit count.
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

        /** How many resolver replies are read before one is taken for the question. */
        const val FORWARD_ATTEMPTS = 3

        /** The length of the fixed header at the start of every message. */
        const val HEADER_BYTES = 12

        /** Flags for a reply from a server that only forwards: recursion was
         * requested, is available, and the question is echoed back. */
        const val REPLY_FLAGS = 0x8580

        /** How long the console may keep an address answer. */
        const val TTL_SECONDS = 60

        /** Packet buffers and the receive buffer asked for on the listener. */
        const val BUFFER_BYTES = 4096
        const val RECEIVE_BUFFER_BYTES = 1_048_576

        /** Receive errors are logged this many times, then the flood is ignored. */
        const val MAX_RECEIVE_ERRORS = 5
    }
}
