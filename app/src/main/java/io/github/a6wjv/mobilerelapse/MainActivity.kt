// ===== app/src/main/java/io/github/a6wjv/mobilerelapse/MainActivity.kt =====
package io.github.a6wjv.mobilerelapse

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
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

/** The app's single screen: a Start/Stop button, the address for the PS5 and the server log. */
class MainActivity : AppCompatActivity(), ServerState.Listener {
    private lateinit var statusView: TextView
    private lateinit var addressesView: TextView
    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var toggleButton: Button

    /**
     * Android 17 (API 37) and newer ask before the app may talk to devices on
     * the local network, which is what the server does. Requested when Start
     * is pressed. Older versions get local access from INTERNET alone.
     */
    private val requestLocalNetwork =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                startServerAfterPermissionCheck()
            } else {
                ServerState.log(
                    "Local network access is not allowed, so the PS5 cannot reach this phone. " +
                            "Allow it under Settings, Apps, Mobile Relapse, Permissions.",
                )
            }
        }

    /** Asked for on Android 13 and newer before the server starts. */
    private val requestNotifications =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            // Start either way. Without the permission the server still runs,
            // but its notification is hidden.
            startServer()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_main)

        statusView = findViewById(R.id.status)
        addressesView = findViewById(R.id.addresses)
        logView = findViewById(R.id.log)
        logScroll = findViewById(R.id.log_scroll)
        toggleButton = findViewById(R.id.toggle)

        // Leave room for the status bar and navigation bar.
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }

        toggleButton.setOnClickListener {
            if (ServerState.status.running) stopServer() else startServerAfterPermissionCheck()
        }
        findViewById<View>(R.id.about).setOnClickListener { showCredits() }
    }

    override fun onStart() {
        super.onStart()
        ServerState.addListener(this)
    }

    override fun onStop() {
        ServerState.removeListener(this)
        super.onStop()
    }

    /** Called by [ServerState] whenever the status or the log changes. */
    override fun refresh() = render()

    private fun render() {
        val status = ServerState.status
        statusView.text = if (status.running) {
            getString(R.string.status_running, status.port)
        } else {
            getString(R.string.status_stopped)
        }
        addressesView.text = when {
            !status.running -> getString(R.string.hint_stopped)
            status.addresses.isEmpty() -> getString(R.string.hint_no_address)
            else -> getString(R.string.hint_running) + "\n\n" + status.addresses.joinToString("\n")
        }
        toggleButton.text = getString(if (status.running) R.string.stop else R.string.start)
        logView.text = ServerState.logText
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun startServerAfterPermissionCheck() {
        // The permission only exists from Android 17 (API 37). On older
        // versions checkSelfPermission() would always say no.
        if (Build.VERSION.SDK_INT >= 37 &&
            ContextCompat.checkSelfPermission(this, LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED
        ) {
            requestLocalNetwork.launch(LOCAL_NETWORK)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        startServer()
    }

    private fun startServer() {
        ContextCompat.startForegroundService(this, Intent(this, ServerService::class.java))
    }

    private fun stopServer() {
        stopService(Intent(this, ServerService::class.java))
    }

    /** Shows the Relapse licence, which must travel with the bundled files. */
    private fun showCredits() {
        val licence = try {
            assets.open("LICENSE").use { it.readBytes().toString(Charsets.UTF_8) }
        } catch (e: IOException) {
            getString(R.string.license_missing)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.about)
            .setMessage(getString(R.string.credits_text) + "\n\n" + licence)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private companion object {
        /** Not a compile-time constant on every SDK, so kept as a plain string. */
        const val LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"
    }
}