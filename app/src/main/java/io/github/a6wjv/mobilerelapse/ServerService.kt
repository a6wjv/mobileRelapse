// ===== app/src/main/java/io/github/a6wjv/mobilerelapse/ServerService.kt =====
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
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.SocketException
import java.security.KeyFactory
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.Collections
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/**
 * Keeps the web server alive while the app is in the background or the screen
 * is off. Android only allows that for a foreground service, which is why a
 * notification stays visible for as long as the server runs.
 */
class ServerService : Service() {
    private val lock = Any()
    private var http: AssetServer? = null
    private var https: AssetServer? = null
    private var dns: DnsRedirector? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var starting = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android expects the notification within a few seconds of starting.
        goForeground()
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        startServerInBackground()
        return START_STICKY
    }

    override fun onDestroy() {
        stopEverything()
        ServerState.log("Server stopped")
        ServerState.update(ServerStatus())
        super.onDestroy()
    }

    /** Android 15 and newer pause a data-sync service after six hours in a day. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        ServerState.log("Android paused the server: it used its six hours of background time for today. Start it again later.")
        stopSelf()
    }

    /**
     * Starts the server on a worker thread. Android's StrictMode throws
     * NetworkOnMainThreadException (which carries no message) when the UDP
     * forwarder calls DatagramSocket.connect() on the main thread, so the
     * whole setup must stay off it.
     */
    private fun startServerInBackground() {
        synchronized(lock) {
            if (starting || http != null) return
            starting = true
        }
        Thread({
            val started = try {
                startServer()
            } finally {
                synchronized(lock) { starting = false }
            }
            Handler(Looper.getMainLooper()).post {
                if (started) {
                    // The port is known now, so the notification can say so.
                    if (synchronized(lock) { http != null }) goForeground()
                } else {
                    stopSelf()
                }
            }
        }, "server-start").start()
    }

    /**
     * Starts the web server, which must work, and the optional helpers around
     * it: the DNS server and HTTPS. A helper that cannot start is logged and
     * skipped instead of stopping the web server.
     */
    private fun startServer(): Boolean = synchronized(lock) {
        if (http != null) return@synchronized true

        startDnsIfPossible()

        val tlsFactory = tlsListenerFactory()
        if (tlsFactory == null) {
            ServerState.log("cert.pem or key.pem is missing, so HTTPS is not served.")
        } else {
            val secure = AssetServer(assets, ServerState::log, tlsFactory)
            if (serveOn(secure, HTTPS_PORTS, "HTTPS")) {
                https = secure
            } else {
                secure.stop()
            }
        }

        val plain = AssetServer(assets, ServerState::log)
        if (!serveOn(plain, HTTP_PORTS, "HTTP")) {
            stopEverything()
            return@synchronized false
        }
        http = plain

        keepAwake()

        // A quick inventory, so a missing file shows up at a glance.
        val scripts = count("src") + count("src/utils")
        ServerState.log(
            "Bundled files: ${count("payloads")} payloads, ${count("offsets")} offsets files, $scripts scripts",
        )
        // The status reports the HTTP port. The addresses listed with it are
        // plain http:// addresses, so the HTTPS port would be the wrong one.
        ServerState.update(
            ServerStatus(running = true, port = plain.port, addresses = reachableAddresses(plain.port)),
        )
        true
    }

    /**
     * Starts the DNS server on the first of its ports that opens. The standard
     * port is 53, which is the only one the console can use. Port 5353 is a
     * diagnostic fallback for when port 53 is refused.
     */
    private fun startDnsIfPossible() {
        val address = wifiAddress()
        if (address == null) {
            ServerState.log("The phone has no Wi-Fi address yet, so the DNS server is not started.")
            return
        }

        val failures = mutableListOf<String>()
        for (port in DNS_PORTS) {
            ServerState.log("Trying the DNS server on port $port")
            val redirector = DnsRedirector(ownAddress = address, log = ServerState::log)
            try {
                redirector.start(port)
            } catch (e: Exception) {
                redirector.stop()
                val reason = describe(e)
                ServerState.log("Port $port was refused: $reason")
                failures.add("$port: $reason")
                continue
            }
            // The server is listening. It is kept so it is closed with the rest.
            dns = redirector
            if (port == DNS_PORT) {
                ServerState.log("DNS server listening on port $port")
            } else {
                ServerState.log("DNS server listening on port $port, which the console cannot use")
                ServerState.log("Port $DNS_PORT was refused, so the console keeps its own DNS setting.")
            }
            return
        }

        ServerState.log(
            "Could not start the DNS server on any port: ${failures.joinToString("; ")}",
        )
        ServerState.log(
            "The web server is starting without the DNS server. Another app on the phone may be using port $DNS_PORT.",
        )
    }

    /** Starts one server on the first of its ports that is free. */
    private fun serveOn(server: AssetServer, ports: IntArray, name: String): Boolean =
        try {
            server.start(ports)
            true
        } catch (e: Exception) {
            server.stop()
            ServerState.log("Could not start the $name server: ${describe(e)}")
            false
        }

    private fun stopEverything() = synchronized(lock) {
        http?.stop()
        http = null
        https?.stop()
        https = null
        dns?.stop()
        dns = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    /**
     * True for the interfaces a console on the same Wi-Fi network can reach:
     * Wi-Fi, Ethernet, hotspot and USB tethering. Cellular interfaces such as
     * rmnet are left out because the console cannot route to them.
     */
    private fun isLanInterface(iface: NetworkInterface): Boolean {
        if (!iface.isUp || iface.isLoopback) return false
        val name = iface.name ?: return false
        return name.startsWith("wlan") ||
                name.startsWith("eth") ||
                name.startsWith("ap") ||
                name.startsWith("swlan") ||
                name.startsWith("softap") ||
                name.startsWith("rndis")
    }

    /** The phone's address on Wi-Fi or Ethernet, which the console can reach over the router. */
    private fun wifiAddress(): InetAddress? {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            for (iface in Collections.list(interfaces)) {
                if (!isLanInterface(iface)) continue
                for (address in Collections.list(iface.inetAddresses)) {
                    if (address is Inet4Address && !address.isLinkLocalAddress) return address
                }
            }
        } catch (e: SocketException) {
            ServerState.log("Could not list network addresses: ${describe(e)}")
        }
        return null
    }

    /**
     * The addresses other devices on the network can use to reach this phone.
     * Each one ends with "/", so it reads as a complete web address.
     */
    private fun reachableAddresses(port: Int): List<String> {
        val result = mutableListOf<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return result
            for (iface in Collections.list(interfaces)) {
                if (!isLanInterface(iface)) continue
                val suffix = if (port == 80) "" else ":$port"
                for (address in Collections.list(iface.inetAddresses)) {
                    if (address is Inet4Address && !address.isLinkLocalAddress) {
                        val url = "http://${address.hostAddress}$suffix/"
                        if (!result.contains(url)) result.add(url)
                    }
                }
            }
        } catch (e: SocketException) {
            ServerState.log("Could not list network addresses: ${describe(e)}")
        }
        return result
    }

    /**
     * Loads the certificate and key from the assets folder. Returns null if
     * either is missing or cannot be read, in which case HTTPS is not served.
     */
    private fun tlsListenerFactory(): ((Int) -> ServerSocket)? {
        val certPem: String
        val keyPem: String
        try {
            certPem = assets.open("cert.pem").use { it.readBytes().toString(Charsets.ISO_8859_1) }
            keyPem = assets.open("key.pem").use { it.readBytes().toString(Charsets.ISO_8859_1) }
        } catch (e: IOException) {
            return null
        }

        return try {
            val certificates = CertificateFactory.getInstance("X.509")
                .generateCertificates(ByteArrayInputStream(certPem.toByteArray(Charsets.ISO_8859_1)))
            val keyDer = pemDer(keyPem)
            val keyFactory = KeyFactory.getInstance("RSA")
            val privateKey = try {
                keyFactory.generatePrivate(PKCS8EncodedKeySpec(keyDer))
            } catch (e: Exception) {
                // The key is in PKCS#1 form (BEGIN RSA PRIVATE KEY). Wrap it.
                keyFactory.generatePrivate(PKCS8EncodedKeySpec(pkcs1ToPkcs8(keyDer)))
            }

            val keyStore = KeyStore.getInstance(KeyStore.getDefaultType())
            keyStore.load(null, null)
            keyStore.setKeyEntry("relapse", privateKey, null, certificates.toTypedArray())

            val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            managers.init(keyStore, null)
            val context = SSLContext.getInstance("TLS")
            context.init(managers.keyManagers, null, null)
            val factory = context.serverSocketFactory
            { port: Int -> factory.createServerSocket(port) }
        } catch (e: Exception) {
            ServerState.log("Could not load the bundled TLS certificate: ${describe(e)}")
            null
        }
    }

    /** Decodes the first PEM block in [text]. */
    private fun pemDer(text: String): ByteArray {
        val begin = text.indexOf("-----BEGIN")
        val bodyStart = text.indexOf('\n', begin) + 1
        val end = text.indexOf("-----END", bodyStart)
        val body = if (begin >= 0 && end > bodyStart) {
            text.substring(bodyStart, end)
        } else {
            text
        }
        return Base64.getMimeDecoder().decode(body)
    }

    /**
     * Wraps a PKCS#1 RSA private key in the PKCS#8 envelope that Java's key
     * reader expects. Both formats use the same encoding rules, so the wrapper
     * is built around the size of the key that was given.
     */
    private fun pkcs1ToPkcs8(pkcs1: ByteArray): ByteArray {
        val inner = ByteArrayOutputStream()
        inner.write(byteArrayOf(0x02, 0x01, 0x00)) // version 0
        // The AlgorithmIdentifier for rsaEncryption, followed by its NULL parameter.
        inner.write(
            byteArrayOf(
                0x30, 0x0d, 0x06, 0x09, 0x2a, 0x86.toByte(), 0x48.toByte(),
                0x86.toByte(), 0xf7.toByte(), 0x0d, 0x01, 0x01, 0x01, 0x05, 0x00,
            ),
        )
        writeLengthPrefixed(inner, 0x04, pkcs1.size)
        inner.write(pkcs1)

        val outer = ByteArrayOutputStream()
        writeLengthPrefixed(outer, 0x30, inner.size())
        outer.write(inner.toByteArray())
        return outer.toByteArray()
    }

    /** Writes a DER tag followed by the length of what comes after it. */
    private fun writeLengthPrefixed(out: ByteArrayOutputStream, tag: Int, length: Int) {
        out.write(tag)
        when {
            length < 0x80 -> out.write(length)
            length < 0x100 -> {
                out.write(0x81)
                out.write(length)
            }
            else -> {
                out.write(0x82)
                out.write(length ushr 8)
                out.write(length and 0xff)
            }
        }
    }

    private fun count(folder: String): Int = assets.list(folder)?.size ?: 0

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

    /** A short description of an error, even one that carries no message. */
    private fun describe(e: Throwable): String = e.message ?: e.javaClass.simpleName

    companion object {
        private const val NOTIFICATION_ID = 1
        private const val CHANNEL_ID = "server"
        private const val ACTION_STOP = "io.github.a6wjv.mobilerelapse.STOP"

        /** The standard DNS port, which is the only one the console can use. */
        private const val DNS_PORT = 53

        /** Ports to try for DNS, in order. Port 5353 is a diagnostic fallback
         * for when port 53 is refused, but the console cannot use it. */
        private val DNS_PORTS = intArrayOf(DNS_PORT, 5353)

        /** Ports to try, in order. 80 is the usual web port, so the address
         * typed on the console needs no port number. */
        private val HTTP_PORTS = intArrayOf(80, 8000)
        private val HTTPS_PORTS = intArrayOf(443, 8443)
    }
}