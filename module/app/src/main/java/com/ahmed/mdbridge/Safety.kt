package com.ahmed.mdbridge

import de.robv.android.xposed.XposedBridge
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Safety chassis for the whole module. Every hook in this project is built on
 * the three primitives in this file, which implement the binding rules of
 * docs/DESIGN.md section 5.1:
 *
 *  1. [KillSwitch] is checked before ANY hook is installed, in every process.
 *  2. [Guard.wrap] gives total Throwable containment: a hook body may log and
 *     fall through to the original behaviour, it may NEVER throw into the
 *     host process (in system_server a thrown exception can mean a watchdog
 *     reboot; in MacroDroid it would crash the automation engine we protect).
 *  3. [Log] is the single, rate-conscious logging funnel (tag `MDBridge` /
 *     `MDShield`), so a hot path can never spam logd into backpressure.
 */
object KillSwitch {
    /**
     * Remote kill-switch (DESIGN.md section 5.3). If this file exists, the
     * module installs ZERO hooks in every process. It can be created from
     * recovery / adb even while Android is bootlooping:
     *
     *     adb shell su -c 'touch /data/local/tmp/mdbridge.DISABLE'
     */
    const val FLAG_PATH = "/data/local/tmp/mdbridge.DISABLE"

    fun isDisabled(): Boolean = try {
        File(FLAG_PATH).exists()
    } catch (t: Throwable) {
        // If we cannot even stat the flag, fail toward STOCK behaviour:
        // treat the module as disabled rather than risk installing hooks.
        true
    }
}

object Log {
    private const val TAG_APP = "MDBridge"
    private const val TAG_SYS = "MDShield"

    fun app(message: String) {
        XposedBridge.log("$TAG_APP: $message")
    }

    fun sys(message: String) {
        XposedBridge.log("$TAG_SYS: $message")
    }

    fun error(where: String, t: Throwable) {
        XposedBridge.log("MDBridge: ERROR in $where: ${t.javaClass.simpleName}: ${t.message}")
    }
}

/**
 * Total exception containment wrapper (DESIGN.md section 5.1 rule 1).
 *
 * Usage: every hook callback body runs inside `Guard.wrap("name") { ... }`.
 * On any Throwable the error is logged and the block simply ends — for a
 * before-hook that means the original method proceeds untouched, which is
 * exactly the fail-open-toward-stock behaviour the design mandates.
 */
object Guard {
    inline fun wrap(where: String, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            Log.error(where, t)
        }
    }
}


/**
 * Lock-free log throttle for hot paths (the system_server veto can be hit in
 * a tight loop by an app-killer module). [tick] returns -1 when the caller
 * should stay silent, otherwise the number of events suppressed since the
 * last line that was allowed through.
 */
object Throttle {
    private class State {
        val lastMs = AtomicLong(Long.MIN_VALUE / 2)
        val suppressed = AtomicInteger(0)
    }

    private val states = ConcurrentHashMap<String, State>()

    fun tick(key: String, intervalMs: Long): Int {
        val st = states.getOrPut(key) { State() }
        val now = System.nanoTime() / 1_000_000L
        val prev = st.lastMs.get()
        if (now - prev >= intervalMs && st.lastMs.compareAndSet(prev, now)) {
            return st.suppressed.getAndSet(0)
        }
        st.suppressed.incrementAndGet()
        return -1
    }
}

/**
 * Second, softer off switch for the system_server veto only: when the system
 * property [PROP] equals "1" the veto passes every call through (hooks stay
 * installed, behaviour is stock). Unlike the flag file it needs no
 * filesystem access, so it does not depend on SELinux letting system_server
 * read /data/local/tmp. Set it from a root shell:
 *
 *     su -c 'setprop sys.mdbridge.veto_off 1'     # veto off
 *     su -c 'setprop sys.mdbridge.veto_off 0'     # veto on again
 *
 * It lasts until reboot. Whether setprop works for this name and whether
 * system_server may read it (property_contexts) is UNVERIFIED on the
 * device: [probe] reports the outcome at install time so the Vector log
 * shows it. A read failure counts as "not off" (the veto stays active).
 */
object VetoSwitch {
    const val PROP = "sys.mdbridge.veto_off"

    @Volatile private var cachedAtMs = Long.MIN_VALUE / 2
    @Volatile private var cached = false

    private fun readRaw(): String {
        val cls = Class.forName("android.os.SystemProperties")
        val get = cls.getMethod("get", String::class.java, String::class.java)
        return (get.invoke(null, PROP, "") as? String) ?: ""
    }

    /** One-shot report for the install-time log line. */
    fun probe(): String = try {
        "readable, value='${readRaw()}'"
    } catch (t: Throwable) {
        "NOT readable (${t.javaClass.simpleName}); veto stays active"
    }

    /** Cached for 2 s so a kill storm costs one property read, not thousands. */
    fun isOff(): Boolean {
        val now = System.nanoTime() / 1_000_000L
        if (now - cachedAtMs < 2_000L) return cached
        cachedAtMs = now
        cached = try {
            readRaw() == "1"
        } catch (t: Throwable) {
            false
        }
        return cached
    }
}

/**
 * Liveness signal for the Layer-0 watchdog. A daemon thread inside
 * MacroDroid's own process rewrites `<dataDir>/files/mdbridge-heartbeat`
 * every [INTERVAL_MS]. It lives in MacroDroid's own data dir because the
 * app's SELinux domain cannot write /data/local/tmp. The root watchdog reads
 * the file's mtime from outside: pid alive but mtime stale means the process
 * is frozen or hung. The thread is separate from MacroDroid's own threads and
 * only starts after the app process is up (so it exists after first unlock).
 */
object Heartbeat {
    const val FILE_NAME = "mdbridge-heartbeat"
    const val INTERVAL_MS = 15_000L

    @Volatile private var started = false

    fun start(dataDir: String?) {
        if (started || dataDir.isNullOrEmpty()) return
        started = true
        try {
            val dir = File(dataDir, "files")
            val file = File(dir, FILE_NAME)
            val th = Thread(Runnable { loop(dir, file) }, "mdbridge-heartbeat")
            th.isDaemon = true
            th.start()
            Log.app("heartbeat started: ${file.path} every ${INTERVAL_MS / 1000}s")
        } catch (t: Throwable) {
            Log.error("Heartbeat.start", t)
        }
    }

    private fun loop(dir: File, file: File) {
        var failedBefore = false
        while (true) {
            try {
                dir.mkdirs()
                file.writeText("${System.currentTimeMillis()} pid=${android.os.Process.myPid()}\n")
                failedBefore = false
            } catch (t: Throwable) {
                if (!failedBefore) Log.error("Heartbeat.write", t)
                failedBefore = true
            }
            try {
                Thread.sleep(INTERVAL_MS)
            } catch (e: InterruptedException) {
                return
            }
        }
    }
}
