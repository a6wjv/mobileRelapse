package io.github.a6wjv.mobilerelapse

import android.os.Handler
import android.os.Looper
import android.text.format.DateFormat
import java.util.concurrent.CopyOnWriteArrayList

data class ServerStatus(
    val running: Boolean = false,
    val port: Int = 0,
    val addresses: List<String> = emptyList(),
)

/** Log storage with optional per-line colors for the startup identity block. */
object ServerState {
    enum class Color { WHITE, GREEN, YELLOW, RED }

    private const val MAX_LINES = 500
    private const val REPEAT_WINDOW_MS = 2_000L

    private val main = Handler(Looper.getMainLooper())
    private val lines = ArrayList<String>()
    private val colors = ArrayList<Color>()
    private val listeners = CopyOnWriteArrayList<Listener>()
    private var lastMessage: String? = null
    private var lastStamp: String = ""
    private var lastLoggedAt: Long = 0L
    private var repeatCount: Int = 1

    var status = ServerStatus()
        private set

    val logText: String
        get() = lines.joinToString("\n")

    val logColors: List<Color>
        get() = colors.toList()

    interface Listener { fun refresh() }

    fun addListener(listener: Listener) { listeners.add(listener); listener.refresh() }
    fun removeListener(listener: Listener) { listeners.remove(listener) }

    fun update(status: ServerStatus) = onMain {
        this.status = status
        listeners.forEach { it.refresh() }
    }

    fun log(message: String) = log(message, Color.WHITE)

    fun log(message: String, color: Color) = onMain {
        val now = System.currentTimeMillis()
        if (message == lastMessage && now - lastLoggedAt <= REPEAT_WINDOW_MS && lines.isNotEmpty()) {
            repeatCount++
            lastLoggedAt = now
            lines[lines.lastIndex] = "$lastStamp  $message (x$repeatCount)"
            listeners.forEach { it.refresh() }
            return@onMain
        }
        val time = DateFormat.format("HH:mm:ss", now).toString()
        lastMessage = message
        lastStamp = time
        lastLoggedAt = now
        repeatCount = 1
        lines.add("$time  $message")
        colors.add(color)
        while (lines.size > MAX_LINES) {
            lines.removeAt(0)
            colors.removeAt(0)
        }
        listeners.forEach { it.refresh() }
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }
}
