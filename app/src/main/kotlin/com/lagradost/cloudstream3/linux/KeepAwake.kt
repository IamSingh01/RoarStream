package com.lagradost.cloudstream3.linux

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Keeps the screen on while a video plays (issue #59), and lets it sleep again when playback pauses or stops.
 * Windows: SetThreadExecutionState, held by one long-lived thread (the request belongs to the thread that made it).
 * Mac: caffeinate prevents display and system idle sleep, tied to this app's PID. Linux: systemd-inhibit.
 */
object KeepAwake {
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "keep-awake").apply { isDaemon = true } }
    @Volatile private var held = false
    private var process: Process? = null

    private interface Kernel32 : com.sun.jna.Library { fun SetThreadExecutionState(flags: Int): Int }
    private val kernel32: Kernel32? by lazy { runCatching { com.sun.jna.Native.load("kernel32", Kernel32::class.java) }.getOrNull() }
    private const val ES_CONTINUOUS = 0x80000000.toInt()
    private const val ES_SYSTEM_REQUIRED = 0x00000001
    private const val ES_DISPLAY_REQUIRED = 0x00000002

    @Synchronized fun on() {
        held = true
        // Re-check the process on every playing event so a crashed caffeinate/inhibitor
        // can be restarted without requiring the user to pause and resume first.
        worker.execute { if (held) apply(true) }
    }

    @Synchronized fun off() {
        held = false
        worker.execute { apply(false) }
    }

    private fun apply(awake: Boolean) = runCatching {
        when {
            Os.isWindows -> kernel32?.SetThreadExecutionState(
                if (awake) ES_CONTINUOUS or ES_SYSTEM_REQUIRED or ES_DISPLAY_REQUIRED else ES_CONTINUOUS)
            awake && process?.isAlive != true -> {
                val pid = ProcessHandle.current().pid().toString()
                // Use the absolute system path: GUI-launched macOS apps may not inherit a shell PATH.
                val cmd = if (Os.isMac) listOf("/usr/bin/caffeinate", "-d", "-i", "-w", pid)
                    else listOf("systemd-inhibit", "--what=idle:sleep", "--who=Stream Goat", "--why=Playing a video", "--mode=block", "sleep", "infinity")
                process = ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
            }
            !awake -> {
                val old = process
                process = null
                if (old?.isAlive == true) {
                    old.destroy()
                    if (!old.waitFor(500, TimeUnit.MILLISECONDS)) old.destroyForcibly()
                }
            }
            else -> Unit
        }
    }.onFailure {
        // Keep the requested state: the next playing event can retry a failed process start.
        System.err.println("W/keep-awake: ${it.message}")
    }
}
