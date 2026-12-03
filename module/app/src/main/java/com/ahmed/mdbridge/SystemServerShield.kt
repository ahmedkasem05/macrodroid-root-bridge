package com.ahmed.mdbridge

import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

/**
 * Layer 2 — the survival shield in system_server (DESIGN.md section 4.3,
 * hook family S1). This is the highest-risk code in the project and is kept
 * deliberately minimal: exactly three vetoes, all verified against Ahmed's
 * own crDroid services.jar in docs/VERIFICATION.md (targets #1–#3, all
 * CONFIRMED). Nothing else in system_server is touched; the never-hook list
 * (DESIGN.md section 5.4) is respected — no OomAdjuster, no boot-path code,
 * no Binder internals, no other AMS methods.
 *
 * What it does: Ahmed runs five aggressive app-killer KernelSU modules.
 * When one of them asks ActivityManagerService to force-stop or kill
 * MacroDroid, the call is vetoed (logged, original method not executed) —
 * but ONLY when the target package is exactly [TARGET_PACKAGE]. Every other
 * package keeps 100% stock behaviour. The veto also prevents the package
 * being parked in the stopped state, which is the damage a watchdog alone
 * cannot undo. Direct SIGKILL from a root shell cannot be vetoed by any
 * Java hook; that vector belongs to the Layer-0 watchdog (kernelsu/).
 *
 * Installation is ATOMIC and FAIL-CLOSED (DESIGN.md section 5.1 rule 5):
 * all three target methods are resolved reflectively first; if any one is
 * missing or has a different signature on the running build (e.g. after a
 * crDroid OTA), NONE of the family is installed and the fact is logged.
 * A half-installed shield is worse than none.
 *
 * The veto is package-wide by design: at this seam there is no reliable
 * caller identity, so the Settings app's own Force Stop button is vetoed
 * too. The documented escape hatch (DESIGN.md section 5.3) is the suspend
 * property [VETO_OFF_PROP]: while root has it set to 1/true, vetoes are
 * suspended (and that fact is re-logged every minute, so a forgotten
 * property cannot silently leave the shield off). That is the supported
 * way to update or uninstall MacroDroid.
 */
object SystemServerShield {

    private const val TARGET_PACKAGE = "com.arlosoft.macrodroid"
    private const val AMS_CLASS = "com.android.server.am.ActivityManagerService"
    private const val VETO_OFF_PROP = "sys.mdbridge.veto_off"
    private const val PROP_CACHE_MS = 5_000L
    private const val LOG_WINDOW_MS = 60_000L

    /** Throttle state for veto logging; counters are approximate under
     *  concurrent Binder threads, which is fine for a log summary. */
    private object VetoLog {
        @Volatile var windowStartMs = 0L
        @Volatile var count = 0
        @Volatile var lastOffLogMs = 0L
    }

    private object PropCache {
        @Volatile var checkedAtMs = 0L
        @Volatile var vetoOff = false
    }

    /** Raw property value, for the install log line (test evidence). */
    private fun vetoOffPropValue(): String = try {
        val cls = Class.forName("android.os.SystemProperties")
        val get = cls.getMethod("get", String::class.java, String::class.java)
        (get.invoke(null, VETO_OFF_PROP, "") as? String) ?: ""
    } catch (t: Throwable) {
        ""
    }

    private fun vetoSuspended(): Boolean {
        val now = System.currentTimeMillis()
        if (now - PropCache.checkedAtMs >= PROP_CACHE_MS) {
            PropCache.checkedAtMs = now
            val v = vetoOffPropValue()
            PropCache.vetoOff = v == "1" || v.equals("true", ignoreCase = true)
        }
        return PropCache.vetoOff
    }

    fun install(lpparam: XC_LoadPackage.LoadPackageParam) {
        val cl = lpparam.classLoader

        val amsClass = XposedHelpers.findClassIfExists(AMS_CLASS, cl)
        if (amsClass == null) {
            Log.sys("family S1 NOT installed (AMS class not found)")
            return
        }

        // VERIFICATION.md target #1 — CONFIRMED:
        //   ActivityManagerService.forceStopPackage(String, int) : void
        val forceStop = XposedHelpers.findMethodExactIfExists(
            amsClass, "forceStopPackage",
            String::class.java, Int::class.javaPrimitiveType
        )
        // VERIFICATION.md target #2 — CONFIRMED:
        //   ActivityManagerService.forceStopPackageLocked(String, int, String) : void
        val forceStopLocked = XposedHelpers.findMethodExactIfExists(
            amsClass, "forceStopPackageLocked",
            String::class.java, Int::class.javaPrimitiveType, String::class.java
        )
        // VERIFICATION.md target #3 — CONFIRMED with corrected signature:
        //   ActivityManagerService.killBackgroundProcesses(String, int) : void
        //   (DESIGN.md wrote (String); the extra int is the userId, read from
        //   Ahmed's own services.jar dex.)
        val killBackground = XposedHelpers.findMethodExactIfExists(
            amsClass, "killBackgroundProcesses",
            String::class.java, Int::class.javaPrimitiveType
        )

        if (forceStop == null || forceStopLocked == null || killBackground == null) {
            Log.sys(
                "family S1 NOT installed (signature mismatch: " +
                    "forceStop=${forceStop != null}, forceStopLocked=${forceStopLocked != null}, " +
                    "killBackground=${killBackground != null})"
            )
            return
        }

        val veto = VetoHook()
        XposedBridge.hookMethod(forceStop, veto)
        XposedBridge.hookMethod(forceStopLocked, veto)
        XposedBridge.hookMethod(killBackground, veto)
        Log.sys(
            "family S1 installed: force-stop/kill veto active for $TARGET_PACKAGE only; " +
                "$VETO_OFF_PROP='${vetoOffPropValue()}'"
        )
    }

    /**
     * Shared before-hook for all three veto targets. All three take the
     * package name as argument 0 and return void, so one hook serves all:
     * if the target is MacroDroid, set the (void) result and return — the
     * Xposed framework then skips the original method. Any other package
     * falls through untouched. The body cannot throw (Guard) and does no
     * I/O, no locking, no Binder calls (DESIGN.md section 5.1 rules 1–3).
     */
    private class VetoHook : XC_MethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) {
            Guard.wrap("SystemServerShield.veto") {
                val pkg = param.args.getOrNull(0) as? String ?: return@wrap
                if (pkg != TARGET_PACKAGE) return@wrap
                val now = System.currentTimeMillis()
                if (vetoSuspended()) {
                    // Suspended for a MacroDroid update/uninstall: let the
                    // call through, but keep saying so once a minute.
                    if (now - VetoLog.lastOffLogMs >= LOG_WINDOW_MS) {
                        VetoLog.lastOffLogMs = now
                        Log.sys("veto OFF by property $VETO_OFF_PROP; allowing ${param.method.name} for $TARGET_PACKAGE")
                    }
                    return@wrap
                }
                param.result = null // void return; skips the original call
                // Rate-conscious logging (DESIGN.md section 5.1): at most
                // one summary line per minute, with the window's count -
                // a killer looping every second must not flood the log.
                VetoLog.count++
                if (now - VetoLog.windowStartMs >= LOG_WINDOW_MS) {
                    val n = VetoLog.count
                    VetoLog.count = 0
                    VetoLog.windowStartMs = now
                    Log.sys("vetoed ${param.method.name} for $TARGET_PACKAGE ($n veto(es) in this window)")
                }
            }
        }
    }
}
