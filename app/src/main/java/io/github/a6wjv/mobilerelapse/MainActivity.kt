package io.github.a6wjv.mobilerelapse

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.SpannableStringBuilder
import android.text.style.ForegroundColorSpan
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.io.IOException

class MainActivity : AppCompatActivity(), ServerState.Listener {
    private lateinit var statusView: TextView
    private lateinit var addressesView: TextView
    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var toggleButton: Button

    private val requestLocalNetwork =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startServerAfterPermissionCheck()
            else ServerState.log("Local network access is not allowed, so the PS5 cannot reach this phone. Allow it under Settings, Apps, Mobile Relapse, Permissions.")
        }

    private val requestNotifications =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { startServer() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_main)
        statusView = findViewById(R.id.status)
        addressesView = findViewById(R.id.addresses)
        logView = findViewById(R.id.log)
        logScroll = findViewById(R.id.log_scroll)
        toggleButton = findViewById(R.id.toggle)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        toggleButton.setOnClickListener { if (ServerState.status.running) stopServer() else startServerAfterPermissionCheck() }
        findViewById<View>(R.id.terminal).setOnClickListener { showTerminal() }
        findViewById<View>(R.id.about).setOnClickListener { showCredits() }
    }

    override fun onStart() { super.onStart(); ServerState.addListener(this) }
    override fun onStop() { ServerState.removeListener(this); super.onStop() }
    override fun refresh() = render()

    private fun render() {
        val status = ServerState.status
        statusView.text = if (status.running) getString(R.string.status_running, status.port) else getString(R.string.status_stopped)
        addressesView.text = when {
            !status.running -> getString(R.string.hint_stopped)
            status.addresses.isEmpty() -> getString(R.string.hint_no_address)
            else -> getString(R.string.hint_running) + "\n\n" + status.addresses.joinToString("\n")
        }
        toggleButton.text = getString(if (status.running) R.string.stop else R.string.start)
        renderLog()
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun renderLog() {
        val text = ServerState.logText
        val colors = ServerState.logColors
        if (colors.isEmpty()) { logView.text = text; return }
        val builder = SpannableStringBuilder()
        var offset = 0
        for (i in colors.indices) {
            val start = offset
            val newline = text.indexOf('\n', start)
            val end = if (i == colors.size - 1 || newline < 0) text.length else newline
            val piece = SpannableString(text.substring(start, end))
            piece.setSpan(
                ForegroundColorSpan(colorFor(colors[i])),
                0,
                piece.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            if (i > 0) builder.append('\n')
            builder.append(piece)
            if (end >= text.length) break
            offset = end + 1
        }
        logView.text = builder
    }

    private fun colorFor(color: ServerState.Color): Int =
        when (color) {
            ServerState.Color.WHITE -> 0xFFFFFFFF.toInt()
            ServerState.Color.GREEN -> 0xFF4CAF50.toInt()
            ServerState.Color.YELLOW -> 0xFFFFC107.toInt()
            ServerState.Color.RED -> 0xFFF44336.toInt()
        }

    private fun startServerAfterPermissionCheck() {
        if (Build.VERSION.SDK_INT >= 37 && ContextCompat.checkSelfPermission(this, LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED) {
            requestLocalNetwork.launch(LOCAL_NETWORK); return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS); return
        }
        startServer()
    }

    private fun startServer() { ContextCompat.startForegroundService(this, Intent(this, ServerService::class.java)) }
    private fun stopServer() { stopService(Intent(this, ServerService::class.java)) }

    private fun showTerminal() {
        val view = layoutInflater.inflate(R.layout.dialog_terminal, null)
        val profileView = view.findViewById<TextView>(R.id.terminal_profile)
        val outputView = view.findViewById<TextView>(R.id.terminal_output)
        val outputScroll = view.findViewById<ScrollView>(R.id.terminal_scroll)
        val input = view.findViewById<EditText>(R.id.terminal_input)
        val session = TerminalSession(this) { line ->
            outputView.append(line + "\n")
            outputScroll.post { outputScroll.fullScroll(View.FOCUS_DOWN) }
        }
        fun use(profile: TerminalSession.Profile) {
            profileView.text = getString(R.string.terminal_profile, profile.label)
            session.start(profile)
        }
        fun submit() {
            val line = input.text.toString().trim()
            if (line.isEmpty()) return
            input.text.clear()
            session.send(line)
        }
        view.findViewById<Button>(R.id.terminal_app).setOnClickListener { use(TerminalSession.Profile.APP) }
        view.findViewById<Button>(R.id.terminal_root).setOnClickListener { use(TerminalSession.Profile.ROOT) }
        view.findViewById<Button>(R.id.terminal_dns).setOnClickListener { use(TerminalSession.Profile.DNS_SERVICE) }
        view.findViewById<Button>(R.id.terminal_run).setOnClickListener { submit() }
        input.setOnEditorActionListener { _, actionId, _ -> if (actionId == EditorInfo.IME_ACTION_SEND) { submit(); true } else false }
        input.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER)) { submit(); true } else false
        }
        outputView.append(getString(R.string.terminal_help) + "\n")
        AlertDialog.Builder(this)
            .setTitle(R.string.terminal_title)
            .setView(view)
            .setPositiveButton(android.R.string.ok, null)
            .setOnDismissListener { session.stop() }
            .create()
            .also { dialog -> dialog.show(); use(TerminalSession.Profile.APP) }
    }

    private fun showCredits() {
        val licence = readAsset("NOTICE.txt") ?: readAsset("LICENSE")
        AlertDialog.Builder(this)
            .setTitle(R.string.about)
            .setMessage(getString(R.string.credits_text) + "\n\n" + (licence ?: getString(R.string.license_missing)))
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun readAsset(path: String): String? = try { assets.open(path).use { it.readBytes().toString(Charsets.UTF_8) } } catch (e: IOException) { null }

    private companion object { const val LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK" }
}
