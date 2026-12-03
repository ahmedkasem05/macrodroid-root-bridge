package com.ahmed.mdbridge

import android.app.Application
import android.content.ContentResolver
import android.provider.Settings
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.io.File

/**
 * Layer 1 — Vector hooks inside MacroDroid's own process (DESIGN.md
 * section 3). Blast radius of any bug here is MacroDroid itself, never the
 * phone. Implemented in this phase, per Phase 1 evidence:
 *
 *  1. The settings gate (DESIGN.md section 3.1, difficulty "Easy"):
 *     exactly two classes in MacroDroid read
 *     `Settings.Secure."enabled_accessibility_services"` directly
 *     (`AccessibilityServiceStateConstraint`, `SetDigitalAssistantAction` —
 *     REPORT.md section B2.4). We hook the `Settings.Secure` getters **in
 *     this process only**. CURRENTLY OBSERVE-ONLY (review 2026-12-03):
 *     the hook logs reads of that key and returns the stock value
 *     unchanged. The value spoof ([SPOOF_ENABLED]) stays OFF until
 *     Phase 6 wires the consumer seams: the spoof alone unlocks nothing
 *     (the real gate is the singleton liveness read, REPORT B2.4) and
 *     would make the constraint and the diagnostics screens lie in the
 *     meantime. Target verified in framework.jar (VERIFICATION.md #13).
 *
 *  2. The Layer-1 heartbeat: a module-owned thread writes an epoch
 *     timestamp into MacroDroid's OWN files dir every 20 s. It lives
 *     there because the app domain cannot touch /data/local/tmp. The
 *     Layer-0 watchdog (root) reads it from outside; a live PID with a
 *     stale heartbeat is the freeze/wedge signal for hook family S2
 *     (DESIGN.md section 4.3). If the process is frozen, every thread -
 *     including this one - stops, which is exactly the signal.
 *
 * Deliberately NOT implemented here yet (documented TODOs, not silent stubs):
 *
 *  - TODO(Phase 6, DESIGN section 3.2): the UI Interaction consumer seam.
 *    `UIInteractionAction` calls obfuscated statics on
 *    `UIInteractionAccessibilityService` whose exact per-op signatures must
 *    be resolved at runtime against the installed MacroDroid build before
 *    hooking; guessing signatures from the 6.2.9 smali map risks hooking
 *    the wrong overload. When resolved, coordinate ops route to
 *    [RootInputBridge] (already implemented and unit-tested).
 *  - TODO(Phase 6): screenshot source replacement at the
 *    `TakeScreenshotAction` / service `j(...)`/`k(...)` seams (REPORT B2.1).
 *  - TODO(Phase 7): `KeyboardOpenCloseTrigger`'s direct read of the main
 *    service singleton field `E` — field reads cannot be hooked; the seam
 *    is the trigger's own state check, to be mapped in Phase 7.
 *  - TODO(Phase 8): node-tree seams and the BeanShell facade
 *    (`AccessibilityServiceAccessImpl`) re-pointing to the root
 *    UiAutomation helper (DESIGN section 4.4).
 *  - The singleton fields themselves (`...JellyBean.E`,
 *    `UIInteractionAccessibilityService.G`) are NEVER faked: a fabricated
 *    service object would explode on its first real call (DESIGN 3.1).
 */
object MacroDroidHooks {

    /** Value spoof for the settings gate: OFF until Phase 6 (see header). */
    private const val SPOOF_ENABLED = false

    private const val KEY = "enabled_accessibility_services"
    private const val OBSERVE_LOG_WINDOW_MS = 60_000L
    private const val HEARTBEAT_FILE = "mdbridge-heartbeat"
    private const val HEARTBEAT_PERIOD_MS = 20_000L

    private object ObserveLog {
        @Volatile var windowStartMs = 0L
        @Volatile var count = 0
    }

    // Flattened component names as stored in the secure setting
    // (package/class, ':'-separated list).
    private const val COMPONENT_MAIN =
        "com.arlosoft.macrodroid/com.arlosoft.macrodroid.triggers.services.MacroDroidAccessibilityServiceJellyBean"
    private const val COMPONENT_UI =
        "com.arlosoft.macrodroid/com.arlosoft.macrodroid.action.services.UIInteractionAccessibilityService"

    fun install(lpparam: XC_LoadPackage.LoadPackageParam) {
        // Heartbeat FIRST, and each hook in its own Guard: a failure in the
        // settings-gate hook must never cost us the freeze signal the
        // watchdog depends on (and vice versa).
        Guard.wrap("MacroDroidHooks.install.heartbeat") { startHeartbeat() }
        Guard.wrap("MacroDroidHooks.install.secureGate") { hookSecureGetters() }
        Log.app(
            "Layer 1 installed: settings gate " +
                (if (SPOOF_ENABLED) "SPOOFING" else "OBSERVE-ONLY (spoof off until Phase 6)") +
                "; heartbeat hook armed (writer starts at Application.onCreate)"
        )
    }

    private fun hookSecureGetters() {
        val hook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                Guard.wrap("MacroDroidHooks.secureGate") {
                    val key = param.args.getOrNull(1) as? String ?: return@wrap
                    if (key != KEY) return@wrap
                    if (SPOOF_ENABLED) {
                        param.result = withBridgeComponents(param.result as? String)
                    } else {
                        // Observe-only: count reads, log at most once a
                        // minute, NEVER alter the stock value.
                        ObserveLog.count++
                        val now = System.currentTimeMillis()
                        if (now - ObserveLog.windowStartMs >= OBSERVE_LOG_WINDOW_MS) {
                            val n = ObserveLog.count
                            ObserveLog.count = 0
                            ObserveLog.windowStartMs = now
                            Log.app("observed read of $KEY (spoof OFF, stock value returned; $n read(s) in window)")
                        }
                    }
                }
            }
        }
        // Settings.Secure.getString(ContentResolver, String)
        XposedHelpers.findAndHookMethod(
            Settings.Secure::class.java, "getString",
            ContentResolver::class.java, String::class.java, hook
        )
        // Settings.Secure.getStringForUser(ContentResolver, String, int)
        XposedHelpers.findAndHookMethod(
            Settings.Secure::class.java, "getStringForUser",
            ContentResolver::class.java, String::class.java,
            Int::class.javaPrimitiveType, hook
        )
    }

    /**
     * Layer-1 heartbeat writer (see header, item 2). A daemon thread owned
     * by the module - never one of MacroDroid's own threads, so app jank
     * cannot stall it; only a genuine freeze/wedge stops it, which is the
     * signal the watchdog looks for. Every failure is swallowed: a dead
     * heartbeat writer degrades freeze detection, never the app.
     */
    @Volatile
    private var heartbeatStarted = false

    private fun startHeartbeat() {
        // handleLoadPackage fires before the Application exists, so the
        // writer starts from a one-shot Application.onCreate hook and
        // captures the app's own files dir from the instance itself.
        XposedHelpers.findAndHookMethod(
            Application::class.java, "onCreate",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    Guard.wrap("MacroDroidHooks.heartbeatStart") {
                        if (heartbeatStarted) return@wrap
                        val app = param.thisObject as? Application ?: return@wrap
                        // Main process only: a live secondary process must
                        // not mask a frozen main process - they share the
                        // same files dir and would keep the beat fresh.
                        if (Application.getProcessName() != app.packageName) return@wrap
                        heartbeatStarted = true
                        val file = File(app.filesDir, HEARTBEAT_FILE)
                        val thread = Thread {
                            while (true) {
                                try {
                                    file.writeText(
                                        (System.currentTimeMillis() / 1000).toString()
                                    )
                                } catch (t: Throwable) {
                                    // Deliberately silent: retry next period.
                                }
                                try {
                                    Thread.sleep(HEARTBEAT_PERIOD_MS)
                                } catch (t: Throwable) {
                                    // Keep beating even if sleep is interrupted.
                                }
                            }
                        }
                        thread.isDaemon = true
                        thread.name = "mdbridge-heartbeat"
                        thread.start()
                        // Logged HERE, where the writer demonstrably starts -
                        // the install line only proves the hook was armed.
                        Log.app("heartbeat thread started (main process, ${HEARTBEAT_PERIOD_MS / 1000}s beat)")
                    }
                }
            }
        )
    }

    /**
     * Returns the setting value with both MacroDroid components present,
     * preserving any other services the user genuinely has enabled.
     * Used only when [SPOOF_ENABLED] is on (Phase 6).
     */
    private fun withBridgeComponents(current: String?): String {
        val parts = current
            ?.split(':')
            ?.filter { it.isNotEmpty() }
            ?.toMutableList()
            ?: mutableListOf()
        for (component in listOf(COMPONENT_MAIN, COMPONENT_UI)) {
            if (component !in parts) parts.add(component)
        }
        return parts.joinToString(":")
    }
}
