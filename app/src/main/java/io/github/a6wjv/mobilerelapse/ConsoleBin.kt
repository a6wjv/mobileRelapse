package io.github.a6wjv.mobilerelapse

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Prepares the app's own BusyBox without Termux.
 *
 * Android 10+ W^X blocks exec() from filesDir when targetSdk >= 29, so the
 * executable BusyBox is shipped as jniLibs/arm64-v8a/libbusybox.so and read
 * from nativeLibraryDir. Applet links live in files/bin and point to it.
 */
object ConsoleBin {
    private const val NATIVE_NAME = "libbusybox.so"
    private const val BUSYBOX_NAME = "busybox"
    private const val APPLET_MARKER = ".applets-installed"

    private val SU_PATHS = listOf(
        "/system/bin/su",
        "/system/xbin/su",
        "/sbin/su",
        "/vendor/bin/su",
        "/product/bin/su",
        "/odm/bin/su",
        "/data/adb/ksu/bin/su",
        "/data/adb/magisk/su",
        "/data/adb/ap/bin/su",
        "/debug_ramfs/.magisk/busybox/su",
    )

    fun binDir(context: Context): File {
        val dir = File(context.filesDir, "bin")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    @Synchronized
    fun prepare(context: Context): File? {
        val dir = binDir(context)
        val native = File(context.applicationInfo.nativeLibraryDir, NATIVE_NAME)
        val busybox = if (native.isFile) {
            native
        } else {
            val fallback = File(dir, BUSYBOX_NAME)
            if (!fallback.isFile) installFallback(context, fallback)
            if (!fallback.isFile) return null
            fallback
        }
        installAppletLinks(dir, busybox)
        return busybox
    }

    private fun installFallback(context: Context, target: File) {
        try {
            context.assets.open(BUSYBOX_NAME).use { input ->
                FileOutputStream(target).use { output -> input.copyTo(output) }
            }
            target.setExecutable(true, false)
        } catch (e: IOException) {
            // No asset fallback. The native library is the normal path.
        }
    }

    private fun installAppletLinks(dir: File, busybox: File) {
        val marker = File(dir, APPLET_MARKER)
        val stamp = busybox.absolutePath + "\n"
        if (marker.isFile && marker.readText() == stamp) return

        val quote: (String) -> String = { "'" + it.replace("'", "'\\''") + "'" }
        val script = "cd " + quote(dir.absolutePath) + " && " +
            "ln -sf " + quote(busybox.absolutePath) + " busybox && " +
            "for applet in \$(" + quote(busybox.absolutePath) + " --list); do " +
            "[ \"\$applet\" = su ] && continue; " +
            "ln -sf " + quote(busybox.absolutePath) + " \"\$applet\"; done"
        try {
            val process = ProcessBuilder("/system/bin/sh", "-c", script)
                .redirectErrorStream(true)
                .start()
            process.inputStream.bufferedReader().use { it.readText() }
            if (process.waitFor() == 0) marker.writeText(stamp)
        } catch (e: Exception) {
            // Applets can still be run as: busybox <applet>
        }
    }

    fun suPath(): String? = SU_PATHS.firstOrNull { File(it).exists() }

    fun buildPath(context: Context): String {
        val entries = mutableListOf<String>()
        entries.add(binDir(context).absolutePath)
        entries.addAll(
            listOf(
                "/system/bin",
                "/system/xbin",
                "/sbin",
                "/vendor/bin",
                "/product/bin",
                "/odm/bin",
                "/data/adb/magisk",
                "/data/adb/ksu/bin",
                "/data/adb/ap/bin",
                "/debug_ramfs/.magisk/busybox",
                "/data/data/com.termux/files/usr/bin",
                "/data/data/com.termux/files/usr/sbin",
            ),
        )
        return entries.distinct().joinToString(":")
    }
}
