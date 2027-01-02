package io.github.a6wjv.mobilerelapse

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.File
import java.io.IOException

class TerminalSession(
    private val context: Context,
    private val onOutput: (String) -> Unit,
) {
    enum class Profile(val label: String) {
        APP("App shell"),
        ROOT("root (su)"),
        DNS_SERVICE("dns-service"),
    }

    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var profile: Profile = Profile.APP

    @Volatile
    private var generation = 0

    @Volatile
    private var busybox: File? = null

    private var currentDir: String? = context.filesDir.absolutePath

    fun start(next: Profile) {
        profile = next
        generation++
        val current = generation
        output("--- ${next.label} selected ---")
        if (next == Profile.ROOT || next == Profile.DNS_SERVICE) {
            val su = ConsoleBin.suPath()
            if (su == null) output("No su found; falling back to the App shell. Root requires a rooted phone.")
            else output("Using $su")
        }
        Thread({
            val bb = ConsoleBin.prepare(context)
            if (current == generation) {
                busybox = bb
                if (bb != null) output("BusyBox: ${bb.absolutePath}")
                else output("BusyBox not available; run tools/download_busybox.py and rebuild")
            }
        }, "terminal-prepare").start()
    }

    fun send(line: String) {
        val command = line.trim()
        if (command.isEmpty()) return
        output("$ $command")
        if (command == "help") { output(helpText); return }
        if (command == "cd" || command.startsWith("cd ")) {
            changeDirectory(command.removePrefix("cd").trim())
            return
        }
        val selected = profile
        val argv = commandFor(selected, command)
        val current = generation
        val dir = currentDir
        Thread({
            try {
                val bb = busybox ?: ConsoleBin.prepare(context).also { busybox = it }
                if (current == generation && bb == null) output("Warning: BusyBox not available")
                val started = builderFor(argv, dir).start()
                try { started.outputStream.close() } catch (e: IOException) {}
                val text = try { started.inputStream.bufferedReader().use { it.readText() } }
                catch (e: IOException) {
                    if (current == generation) output("Read failed: ${e.message ?: e.javaClass.simpleName}")
                    ""
                }
                val code = try { started.waitFor() } catch (e: InterruptedException) { -1 }
                if (current == generation) {
                    if (text.isNotBlank()) output(text.trimEnd())
                    output("--- exit code $code ---")
                }
            } catch (e: IOException) {
                if (current == generation) output("Could not run command: ${e.message ?: e.javaClass.simpleName}")
            }
        }, "terminal-run").start()
    }

    private fun changeDirectory(pathArg: String) {
        val home = context.filesDir.absolutePath
        val requested = when (pathArg) {
            "", "~" -> home
            "-" -> currentDir?.let { File(it).parent } ?: home
            else -> if (pathArg.startsWith("/")) pathArg else File(currentDir ?: home, pathArg).path
        }
        val dir = File(requested)
        if (!dir.isDirectory) {
            output("cd: not a directory: $requested")
            return
        }
        currentDir = try { dir.canonicalPath } catch (e: IOException) { dir.absolutePath }
        output(currentDir ?: requested)
    }

    fun stop() { generation++ }

    private fun builderFor(argv: List<String>, workingDir: String?): ProcessBuilder {
        val builder = ProcessBuilder(argv)
        if (workingDir != null) {
            val dir = File(workingDir)
            if (dir.isDirectory) builder.directory(dir)
        }
        val env = builder.environment()
        env["PATH"] = ConsoleBin.buildPath(context)
        env["HOME"] = context.filesDir.absolutePath
        env["TMPDIR"] = context.cacheDir.absolutePath
        env["TERM"] = "xterm-256color"
        return builder
    }

    private fun commandFor(selected: Profile, command: String): List<String> {
        val su = ConsoleBin.suPath()
        val path = ConsoleBin.buildPath(context)
        return when (selected) {
            Profile.APP -> listOf("/system/bin/sh", "-c", command)
            Profile.ROOT -> if (su == null) listOf("/system/bin/sh", "-c", command) else listOf(su, "-c", "export PATH=${shellQuote(path)}; $command")
            Profile.DNS_SERVICE -> if (su == null) listOf("/system/bin/sh", "-c", command) else {
                val quoted = shellQuote(command)
                val script = "export PATH=${shellQuote(path)}; if command -v sudo >/dev/null 2>&1; then sudo -u dns-service sh -c $quoted; else su -s /system/bin/sh dns-service -c $quoted; fi"
                listOf(su, "-c", script)
            }
        }
    }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private fun output(text: String) { main.post { onOutput(text) } }

    private companion object {
        val helpText = """
            Built-in terminal (BusyBox, no Termux needed).
              App: /system/bin/sh with the app BusyBox first on PATH.
              Root (su): su -c <command> (falls back to App shell if su is missing).
              dns-service: su -> sudo -u dns-service or su ... dns-service.
              cd is remembered; plain cd goes to HOME.
            Try:
              busybox --list
              echo ${'$'}PATH
              id
              pwd
              cd /sdcard
              ls
            Root requires the phone to be rooted. App commands work without root.
        """.trimIndent()
    }
}
