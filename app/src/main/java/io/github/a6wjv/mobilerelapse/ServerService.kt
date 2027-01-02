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
import android.os.Process
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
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

class ServerService : Service() {
    private val lock = Any()
    private var http: AssetServer? = null
    private var https: AssetServer? = null
    private val dnsServers = mutableListOf<DnsRedirector>()
    private var wakeLock: PowerManager.WakeLock? = null
    private var starting = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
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

    override fun onTimeout(startId: Int, fgsType: Int) {
        ServerState.log("Android paused the server: it used its six hours of background time for today. Start it again later.")
        stopSelf()
    }

    private fun startServerInBackground() {
        synchronized(lock) {
            if (starting || http != null) return
            starting = true
        }
        Thread({
            val started = try { startServer() } finally { synchronized(lock) { starting = false } }
            Handler(Looper.getMainLooper()).post {
                if (started) {
                    if (synchronized(lock) { http != null }) goForeground()
                } else {
                    stopSelf()
                }
            }
        }, "server-start").start()
    }

    private fun startServer(): Boolean = synchronized(lock) {
        if (http != null) return@synchronized true

        val identity = identityInfo()
        printIdentityHeader(identity)
        startDnsServers(identity)

        val tlsFactory = tlsListenerFactory()
        if (tlsFactory == null) {
            ServerState.log("cert.pem or key.pem is missing, so HTTPS is not served.", ServerState.Color.YELLOW)
        } else {
            val secure = AssetServer(assets, ServerState::log, tlsFactory, "HTTPS")
            if (serveOn(secure, HTTPS_PORTS, "HTTPS")) https = secure else secure.stop()
        }

        val plain = AssetServer(assets, ServerState::log, label = "HTTP")
        if (!serveOn(plain, HTTP_PORTS, "HTTP")) {
            stopEverything()
            return@synchronized false
        }
        http = plain
        keepAwake()
        logAssetInventory()
        ServerState.update(ServerStatus(running = true, port = plain.port, addresses = reachableAddresses(plain.port)))
        true
    }

    private data class Identity(val kind: Kind, val uid: Int) {
        enum class Kind { ROOT, DNS_SERVICE, ROOTED_APP, UNROOTED }
    }

    private fun identityInfo(): Identity {
        val uid = Process.myUid()
        val appUid = try {
            packageManager.getApplicationInfo(packageName, 0).uid
        } catch (e: Exception) {
            uid
        }
        val user = System.getenv("USER") ?: System.getenv("LOGNAME") ?: ""
        val isDnsService = uid != appUid || user.contains("dns-service", ignoreCase = true)
        val rootAvailable = ConsoleBin.suPath() != null ||
                File("/data/adb/magisk").isDirectory ||
                File("/data/adb/ksu").isDirectory ||
                File("/data/adb/ap").isDirectory ||
                File("/system/bin/su").exists()
        val kind = when {
            uid == 0 -> Identity.Kind.ROOT
            isDnsService -> Identity.Kind.DNS_SERVICE
            rootAvailable -> Identity.Kind.ROOTED_APP
            else -> Identity.Kind.UNROOTED
        }
        return Identity(kind, uid)
    }

    private fun printIdentityHeader(identity: Identity) {
        when (identity.kind) {
            Identity.Kind.ROOT -> {
                ServerState.log("Welcome, root @uid ${identity.uid}.", ServerState.Color.WHITE)
                ServerState.log("✅ DNS server running", ServerState.Color.GREEN)
                ServerState.log("Sending PS5 WebKit Autoloader $AUTOLOADER_VERSION assets...", ServerState.Color.WHITE)
                ServerState.log(
                    "Access the PS5 WebKit Autoloader in Settings > Guide & Tips, Health & Safety, and Other Information > Guide and Tips > User's Guide.",
                    ServerState.Color.WHITE,
                )
                ServerState.log(
                    "Tip: running the server as dns-service is better than root. dns-service only needs CAP_NET_BIND_SERVICE for port 53, so a compromised server cannot obtain full root.",
                    ServerState.Color.YELLOW,
                )
                ServerState.log(
                    "Terminal/Console tips (Root profile): tsu; useradd -r -s /bin/false dns-service; setcap 'cap_net_bind_service=+ep' /path/to/dns-binary; sudo -u dns-service /path/to/dns-binary",
                    ServerState.Color.YELLOW,
                )
            }
            Identity.Kind.DNS_SERVICE -> {
                ServerState.log("Welcome, dns-service @uid ${identity.uid}.", ServerState.Color.WHITE)
                ServerState.log("✅ DNS server running", ServerState.Color.GREEN)
                ServerState.log("Sending PS5 WebKit Autoloader $AUTOLOADER_VERSION assets...", ServerState.Color.WHITE)
                ServerState.log(
                    "Access the DNS server on your PS5 in Settings > Guide & Tips, Health & Safety, and Other Information > Guide and Tips > User's Guide.",
                    ServerState.Color.WHITE,
                )
            }
            Identity.Kind.ROOTED_APP -> {
                ServerState.log("Your device is rooted.", ServerState.Color.WHITE)
                ServerState.log(
                    "Run the server as dns-service instead of root. dns-service has a smaller security scope: only the port-53 bind capability, not full root.",
                    ServerState.Color.YELLOW,
                )
                ServerState.log(
                    "Terminal/Console tips: tsu; useradd -r -s /bin/false dns-service; setcap 'cap_net_bind_service=+ep' /path/to/dns-binary; sudo -u dns-service /path/to/dns-binary",
                    ServerState.Color.YELLOW,
                )
            }
            Identity.Kind.UNROOTED -> {
                ServerState.log("❌ your device is not rooted!", ServerState.Color.RED)
                ServerState.log(
                    "Install a kernel patch (KernelSU or Magisk) to add root privileges. Warning! fastboot oem unlock / fastboot flashing unlock requires a data wipe! Unlocking the bootloader will wipe all user data and settings.",
                    ServerState.Color.WHITE,
                )
                ServerState.log("⚠️ DNS server running on port $DNS_DEBUG_PORT (for debugging/testing).", ServerState.Color.YELLOW)
                ServerState.log(
                    "Stock PS5s don't ship with a native web browser. For the WebKit exploit to load on a stock PS5, the server HAS to run on port 53, which is a privileged port that you don't have permissions to bind to - and that is the only way to access the DNS server in Settings > Guide & Tips, Health & Safety, and Other Information > Guide and Tips > User's Guide. If you have previously jailbroken your PS5 and/or have access to a web browser, you can still access the DNS server by entering the server's IP address (see: https://github.com/ps5xploit/WBrowser).",
                    ServerState.Color.WHITE,
                )
            }
        }
    }

    private fun startDnsServers(identity: Identity) {
        val address = wifiAddress()
        if (address == null) {
            ServerState.log("The phone has no Wi-Fi address yet, so the DNS server is not started.", ServerState.Color.YELLOW)
            return
        }
        startDnsServer(address, DNS_DEBUG_PORT)
        startDnsServer(address, DNS_PORT)
    }

    private fun startDnsServer(address: InetAddress, port: Int): DnsRedirector? {
        val redirector = DnsRedirector(ownAddress = address, log = ServerState::log)
        return try {
            redirector.start(port)
            dnsServers.add(redirector)
            redirector
        } catch (e: Exception) {
            redirector.stop()
            if (port == DNS_PORT) {
                ServerState.log("Port $DNS_PORT refused: ${describe(e)} (app uid ${Process.myUid()}).", ServerState.Color.RED)
                ServerState.log(getString(R.string.dns_port_53_help), ServerState.Color.WHITE)
            } else {
                ServerState.log("Port $port refused: ${describe(e)}", ServerState.Color.YELLOW)
            }
            null
        }
    }

    private fun serveOn(server: AssetServer, ports: IntArray, name: String): Boolean =
        try { server.start(ports); true } catch (e: Exception) {
            server.stop()
            ServerState.log("Could not start the $name server: ${describe(e)}", ServerState.Color.RED)
            false
        }

    private fun stopEverything() = synchronized(lock) {
        http?.stop(); http = null
        https?.stop(); https = null
        dnsServers.forEach { it.stop() }; dnsServers.clear()
        wakeLock?.let { if (it.isHeld) it.release() }; wakeLock = null
    }

    private fun logAssetInventory() {
        val scripts = count("src") + count("vendor/wobkot/src") + count("vendor/wobkot/src/ps5")
        ServerState.log("Bundled assets: ${count("payloads")} payloads, ${count("offsets")} offsets, ${count("shared")} shared files, $scripts scripts")
        val rootElfs = assets.list("")?.filter { it.endsWith(".elf") }.orEmpty()
        val target = rootElfs.firstOrNull { it.startsWith("ps5-unified-autoloader") }
        if (target != null) {
            val fallback = if (assets.list("payloads")?.contains("pldmgr.elf") == true) {
                "; payloads/pldmgr.elf is available as a fallback"
            } else {
                ""
            }
            ServerState.log(
                "Autoloader payload: $target (Payload Manager v$PAYLOAD_MANAGER_VERSION embedded$fallback)",
                ServerState.Color.WHITE,
            )
        } else {
            ServerState.log(
                "No ps5-unified-autoloader ELF found in assets; run tools/sync_assets.py and rebuild.",
                ServerState.Color.YELLOW,
            )
        }
    }

    private fun isLanInterface(iface: NetworkInterface): Boolean {
        if (!iface.isUp || iface.isLoopback) return false
        val name = iface.name ?: return false
        return name.startsWith("wlan") || name.startsWith("eth") || name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("softap") || name.startsWith("rndis")
    }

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

    private fun tlsListenerFactory(): ((Int) -> ServerSocket)? {
        val certPem: String
        val keyPem: String
        try {
            certPem = assets.open("cert.pem").use { it.readBytes().toString(Charsets.ISO_8859_1) }
            keyPem = assets.open("key.pem").use { it.readBytes().toString(Charsets.ISO_8859_1) }
        } catch (e: IOException) { return null }
        return try {
            val certificates = CertificateFactory.getInstance("X.509").generateCertificates(ByteArrayInputStream(certPem.toByteArray(Charsets.ISO_8859_1)))
            val keyDer = pemDer(keyPem)
            val keyFactory = KeyFactory.getInstance("RSA")
            val privateKey = try { keyFactory.generatePrivate(PKCS8EncodedKeySpec(keyDer)) } catch (e: Exception) { keyFactory.generatePrivate(PKCS8EncodedKeySpec(pkcs1ToPkcs8(keyDer))) }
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

    private fun pemDer(text: String): ByteArray {
        val begin = text.indexOf("-----BEGIN")
        val bodyStart = text.indexOf('\n', begin) + 1
        val end = text.indexOf("-----END", bodyStart)
        val body = if (begin >= 0 && end > bodyStart) text.substring(bodyStart, end) else text
        return Base64.getMimeDecoder().decode(body)
    }

    private fun pkcs1ToPkcs8(pkcs1: ByteArray): ByteArray {
        val inner = ByteArrayOutputStream()
        inner.write(byteArrayOf(0x02, 0x01, 0x00))
        inner.write(byteArrayOf(0x30, 0x0d, 0x06, 0x09, 0x2a, 0x86.toByte(), 0x48.toByte(), 0x86.toByte(), 0xf7.toByte(), 0x0d, 0x01, 0x01, 0x01, 0x05, 0x00))
        writeLengthPrefixed(inner, 0x04, pkcs1.size)
        inner.write(pkcs1)
        val outer = ByteArrayOutputStream()
        writeLengthPrefixed(outer, 0x30, inner.size())
        outer.write(inner.toByteArray())
        return outer.toByteArray()
    }

    private fun writeLengthPrefixed(out: ByteArrayOutputStream, tag: Int, length: Int) {
        out.write(tag)
        when {
            length < 0x80 -> out.write(length)
            length < 0x100 -> { out.write(0x81); out.write(length) }
            else -> { out.write(0x82); out.write(length ushr 8); out.write(length and 0xff) }
        }
    }

    private fun count(folder: String): Int = assets.list(folder)?.size ?: 0

    private fun keepAwake() {
        val power = getSystemService(Context.POWER_SERVICE) as PowerManager
        val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:server")
        lock.acquire()
        wakeLock = lock
    }

    private fun goForeground() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW))
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, ServerService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val status = ServerState.status
        val text = if (status.running) getString(R.string.notification_running, status.port) else getString(R.string.notification_starting)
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

    private fun describe(e: Throwable): String = e.message ?: e.javaClass.simpleName

    companion object {
        private const val NOTIFICATION_ID = 1
        private const val CHANNEL_ID = "server"
        private const val ACTION_STOP = "io.github.a6wjv.mobilerelapse.STOP"
        private const val AUTOLOADER_VERSION = "0.9.1"
        private const val PAYLOAD_MANAGER_VERSION = "0.6.7"
        private const val DNS_PORT = 53
        private const val DNS_DEBUG_PORT = 5353
        private val HTTP_PORTS = intArrayOf(80, 8000)
        private val HTTPS_PORTS = intArrayOf(443, 8443)
    }
}