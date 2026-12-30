package io.github.a6wjv.mobilerelapse

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.SocketException
import java.util.Collections

/**
 * Keeps the web server alive while the app is in the background or the screen
 * is off. Android only allows that for a foreground service, which is why a
 * notification stays visible for as long as the server runs.
 */
class ServerService : Service() {
    private var server: AssetServer? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android expects the notification within a few seconds of starting.
        goForeground()
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (server == null && !startServer()) {
            stopSelf()
            return START_NOT_STICKY
        }
        // Refresh the notification now that the port is known.
        goForeground()
        return START_STICKY
    }

    override fun onDestroy() {
        server?.stop()
        server = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        ServerState.log("Server stopped")
        ServerState.update(ServerStatus())
        super.onDestroy()
    }

    /** Android 15 and newer pause a data-sync service after six hours in a day. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        ServerState.log("Android paused the server: it used its six hours of background time for today. Start it again later.")
        stopSelf()
    }

    /** Starts listening on the first free port. Returns false if none could be opened. */
    private fun startServer(): Boolean {
        val newServer = AssetServer(assets, ServerState::log)
        try {
            newServer.start(PORTS)
        } catch (e: IOException) {
            newServer.stop()
            ServerState.log("Could not start the server: ${e.message}")
            return false
        }
        server = newServer
        keepAwake()

        // A quick inventory, so a missing file shows up at a glance.
        val scripts = count("src") + count("src/utils")
        ServerState.log(
            "Bundled files: ${count("payloads")} payloads, ${count("offsets")} offsets files, $scripts scripts",
        )
        ServerState.update(
            ServerStatus(running = true, port = newServer.port, addresses = reachableAddresses(newServer.port)),
        )
        return true
    }

    private fun count(folder: String): Int = assets.list(folder)?.size ?: 0

    /**
     * The addresses other devices on the network can use to reach this phone.
     * Each one ends with "/", so it reads as a complete web address.
     */
    private fun reachableAddresses(port: Int): List<String> {
        val result = mutableListOf<String>()
        try {
            val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces() ?: return result)
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                val suffix = if (port == 80) "" else ":$port"
                for (address in Collections.list(iface.inetAddresses)) {
                    if (address is Inet4Address && !address.isLinkLocalAddress) {
                        result.add("http://${address.hostAddress}$suffix/")
                    }
                }
            }
        } catch (e: SocketException) {
            ServerState.log("Could not list network addresses: ${e.message}")
        }
        return result
    }

    /** Holds a partial wake lock so the phone keeps answering with the screen off. */
    private fun keepAwake() {
        val power = getSystemService(Context.POWER_SERVICE) as PowerManager
        val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:server")
        lock.acquire()
        wakeLock = lock
    }

    private fun goForeground() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.notification_channel),
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, ServerService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val status = ServerState.status
        val text = if (status.running) {
            getString(R.string.notification_running, status.port)
        } else {
            getString(R.string.notification_starting)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(R.drawable.ic_notification, getString(R.string.stop), stop)
            .build()
    }

    companion object {
        private const val NOTIFICATION_ID = 1
        private const val CHANNEL_ID = "server"
        private const val ACTION_STOP = "io.github.a6wjv.mobilerelapse.STOP"

        /** Ports to try, in order. 80 is the usual web port, so the address
         * typed on the PS5 needs no port number. */
        private val PORTS = intArrayOf(80, 8000)
    }
}
