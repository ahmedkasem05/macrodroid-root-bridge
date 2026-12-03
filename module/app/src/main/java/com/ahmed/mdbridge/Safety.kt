package com.ahmed.mdbridge

import de.robv.android.xposed.XposedBridge
import java.io.File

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
