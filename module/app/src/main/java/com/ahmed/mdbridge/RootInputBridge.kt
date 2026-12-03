package com.ahmed.mdbridge

import java.io.DataOutputStream

/**
 * Root input bridge: coordinate UI operations (tap / swipe / key) executed
 * through a persistent `su` shell — the same mechanism MacroDroid itself
 * already uses for its root actions and touch replay (REPORT.md section B1).
 * This is the execution half of the Layer-1 coordinate seam (DESIGN.md
 * section 3.2, Phase 6): when the UI Interaction consumer seam is hooked,
 * coordinate ops are translated into calls here instead of into the
 * (absent) accessibility service.
 *
 * SECURITY CONTRACT (DESIGN.md section 3.3): the bridge exposes only
 * MacroDroid-shaped operations with integer arguments. Command strings are
 * built EXCLUSIVELY from validated [Int] values by [InputCommands] — no
 * caller-supplied string ever reaches the shell, so there is no shell
 * injection surface and no raw-shell passthrough for other apps.
 *
 * This file has no Android imports on purpose: the command builder is pure
 * JVM logic and is unit-tested off-device (see module/local-test/).
 */
object InputCommands {

    // Generous upper bounds for any phone/tablet display geometry.
    private const val MAX_COORD = 20_000
    private const val MAX_DURATION_MS = 60_000
    private const val MAX_KEYCODE = 1_000

    private fun coord(v: Int): Int {
        require(v in 0..MAX_COORD) { "coordinate out of range: $v" }
        return v
    }

    /** `input tap x y` */
    fun tap(x: Int, y: Int): String =
        "input tap ${coord(x)} ${coord(y)}"

    /** `input swipe x1 y1 x2 y2 durationMs` */
    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): String {
        require(durationMs in 0..MAX_DURATION_MS) { "duration out of range: $durationMs" }
        return "input swipe ${coord(x1)} ${coord(y1)} ${coord(x2)} ${coord(y2)} $durationMs"
    }

    /** `input keyevent code` — e.g. 26 = POWER (lock), 3 = HOME, 4 = BACK. */
    fun keyEvent(keyCode: Int): String {
        require(keyCode in 0..MAX_KEYCODE) { "keycode out of range: $keyCode" }
        return "input keyevent $keyCode"
    }
}

/**
 * Stateful executor holding one persistent root shell. All methods are
 * synchronized and fail-soft (a `true` return means the command was written
 * to the shell, not that it ran successfully; `su` being denied shows up
 * only as the shell dying before the next call): any failure closes the shell, returns false,
 * and the next call transparently tries to open a fresh one. Nothing here
 * throws to a caller.
 */
class RootInputBridge {

    private var process: Process? = null
    private var stdin: DataOutputStream? = null

    @Synchronized
    fun tap(x: Int, y: Int): Boolean = exec(InputCommands.tap(x, y))

    @Synchronized
    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): Boolean =
        exec(InputCommands.swipe(x1, y1, x2, y2, durationMs))

    @Synchronized
    fun keyEvent(keyCode: Int): Boolean = exec(InputCommands.keyEvent(keyCode))

    private fun exec(command: String): Boolean {
        return try {
            val out = ensureShell() ?: return false
            out.writeBytes(command + "\n")
            out.flush()
            true
        } catch (t: Throwable) {
            Log.error("RootInputBridge.exec", t)
            closeQuietly()
            false
        }
    }

    private fun ensureShell(): DataOutputStream? {
        val live = process
        if (live != null && live.isAlive && stdin != null) return stdin
        closeQuietly()
        return try {
            // stderr is merged into stdout and stdout is drained by a daemon
            // thread: an unread su pipe fills up (~64 KB) and then blocks the
            // shell, which would silently freeze every later input command.
            val p = ProcessBuilder("su").redirectErrorStream(true).start()
            val drain = Thread(Runnable {
                try {
                    val buf = ByteArray(1024)
                    val ins = p.inputStream
                    while (ins.read(buf) >= 0) { /* discard */ }
                } catch (t: Throwable) {
                    // Pipe closed: shell is gone, nothing to drain.
                }
            }, "mdbridge-su-drain")
            drain.isDaemon = true
            drain.start()
            process = p
            stdin = DataOutputStream(p.outputStream)
            stdin
        } catch (t: Throwable) {
            Log.error("RootInputBridge.ensureShell", t)
            null
        }
    }

    private fun closeQuietly() {
        try {
            // Ask the root shell to exit so it does not outlive us as an orphan.
            stdin?.writeBytes("exit\n")
            stdin?.flush()
        } catch (t: Throwable) {
            // Already dead.
        }
        try {
            stdin?.close()
        } catch (t: Throwable) {
            // Closing a dead shell must never throw.
        }
        try {
            process?.destroy()
        } catch (t: Throwable) {
            // Same contract as above.
        }
        stdin = null
        process = null
    }
}
