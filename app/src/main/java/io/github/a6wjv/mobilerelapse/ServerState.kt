package io.github.a6wjv.mobilerelapse

import android.os.Handler
import android.os.Looper
import android.text.format.DateFormat
import java.util.concurrent.CopyOnWriteArrayList

/** What the server is doing right now. */
data class ServerStatus(
    val running: Boolean = false,
    /** The port being listened on, or 0 when the server is stopped. */
    val port: Int = 0,
    /** Addresses other devices can use to reach this phone, one per line. */
    val addresses: List<String> = emptyList(),
)

/**
 * The meeting point between the service, which runs the server, and the
 * activity, which shows what it is doing. Both live in the same process.
 * Everything here is handled on the main thread; log lines arriving from
 * the server's own threads are handed over first.
 */
object ServerState {
    private const val MAX_LINES = 400
    private val main = Handler(Looper.getMainLooper())
    private val lines = ArrayList<String>()
    private val listeners = CopyOnWriteArrayList<Listener>()

    var status = ServerStatus()
        private set

    /** The whole log, as one block of text. */
    val logText: String
        get() = lines.joinToString("\n")

    interface Listener {
        /** Called on the main thread whenever the status or the log changes. */
        fun refresh()
    }

    fun addListener(listener: Listener) {
        listeners.add(listener)
        listener.refresh()
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    fun update(status: ServerStatus) = onMain {
        this.status = status
        listeners.forEach { it.refresh() }
    }

    fun log(message: String) = onMain {
        val time = DateFormat.format("HH:mm:ss", System.currentTimeMillis())
        lines.add("$time  $message")
        while (lines.size > MAX_LINES) lines.removeAt(0)
        listeners.forEach { it.refresh() }
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }
}
