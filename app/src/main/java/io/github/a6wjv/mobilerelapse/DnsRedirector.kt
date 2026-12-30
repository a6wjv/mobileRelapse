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
    private var socket: DatagramSocket? = null
    private val workers = Executors.newFixedThreadPool(4)
    private val seenNames: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** One socket per worker thread for the upstream resolver. */
    private val forwardSockets: ThreadLocal<DatagramSocket> =
        object : ThreadLocal<DatagramSocket>() {
            override fun initialValue(): DatagramSocket {
                val s = DatagramSocket()
                s.connect(InetAddress.getByName(upstream), 53)
                s.soTimeout = UPSTREAM_TIMEOUT_MS
                return s
            }
        }

    /** Starts listening on the given port. The standard DNS port is 53. */
    @Throws(IOException::class)
    fun start(port: Int) {
        val s = DatagramSocket(null)
        s.reuseAddress = true
        s.bind(InetSocketAddress(port))
        socket = s
        Thread({ run() }, "dns-accept").start()
    }

    /** Stops listening. */
    fun stop() {
        socket?.close()
        socket = null
        workers.shutdownNow()
    }

    private fun run() {
        val s = socket ?: return
        val buffer = ByteArray(4096)
        while (!s.isClosed) {
            val packet = try {
                val p = DatagramPacket(buffer, buffer.size)
                s.receive(p)
                p
            } catch (e: IOException) {
                if (s.isClosed) return
                continue
            }
            val query = ByteArray(packet.length)
            System.arraycopy(buffer, 0, query, 0, packet.length)
            val client = InetSocketAddress(packet.address, packet.port)
            try {
                workers.execute { serve(s, client, query) }
            } catch (e: RejectedExecutionException) {
                return
            }
        }
    }

    private fun serve(listener: DatagramSocket, client: InetSocketAddress, query: ByteArray) {
        val reply = answer(query)
        if (reply == null || listener.isClosed) return
        try {
            listener.send(DatagramPacket(reply, reply.size, client))
        } catch (e: IOException) {
            // The console went away; nothing to do.
        }
    }

    private fun answer(query: ByteArray): ByteArray? {
        if (query.size < 12) return null
        // QR bit set means a response, not a question.
        if ((query[2].toInt() and 0x80) != 0) return null
        val q = parseQuestion(query) ?: return null
        if (seenNames.add(q.name)) log("DNS asked for ${q.name}")
        if (!isGuideHost(q.name)) return forward(query)
        return if (q.type == TYPE_A) {
            okResponse(query, listOf(aRecord(ownAddress.address)))
        } else {
            okResponse(query, emptyList())
        }
    }

    /** Names the console's User Guide is served from, answered with this phone. */
    private fun isGuideHost(name: String): Boolean =
        name.lowercase().let { n ->
            n.endsWith("playstation.net") || n.endsWith("playstation.com")
        }

    private fun forward(query: ByteArray): ByteArray? {
        val upstreamSocket = forwardSockets.get()!!
        var reply: ByteArray? = null
        try {
            upstreamSocket.send(DatagramPacket(query, query.size))
            val buffer = ByteArray(4096)
            val packet = DatagramPacket(buffer, buffer.size)
            upstreamSocket.receive(packet)
            reply = buffer.copyOfRange(0, packet.length)
        } catch (e: IOException) {
            log("DNS forward failed: ${e.message}")
        }
        return reply
    }

    private fun parseQuestion(query: ByteArray): Question? {
        var offset = 12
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
            offset = next
        }
        if (offset + 4 > query.size) return null
        val type = read16(query, offset)
        val qclass = read16(query, offset + 2)
        if (qclass != CLASS_IN) return null
        return Question(labels.toString(), type)
    }

    /**
     * Builds a reply that repeats the question and carries the given records.
     */
    private fun okResponse(query: ByteArray, answers: List<ResourceRecord>): ByteArray? {
        if (answers.size > 0xffff) return null
        val out = ByteArrayOutputStream(128)
        write16(out, read16(query, 0))
        write16(out, 0x8180)
        write16(out, 1)
        write32(out, 0)
        write16(out, 0)
        write16(out, 0)
        out.write(query, 12, query.size - 12)
        for (answer in answers) {
            // A pointer to the name inside the question saves repeating it.
            write16(out, 0xC00C)
            write16(out, answer.type)
            write16(out, CLASS_IN)
            write32(out, answer.ttl)
            write16(out, 0)
            write16(out, answer.data.size)
            out.write(answer.data)
        }
        out.flush()
        return out.toByteArray()
    }

    private fun aRecord(ip: ByteArray): ResourceRecord = ResourceRecord(TYPE_A, 60, ip)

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

    private class Question(val name: String, val type: Int)

    private class ResourceRecord(val type: Int, val ttl: Int, val data: ByteArray)

    private companion object {
        const val CLASS_IN = 1
        const val TYPE_A = 1
        const val UPSTREAM_TIMEOUT_MS = 4_000
    }
}
