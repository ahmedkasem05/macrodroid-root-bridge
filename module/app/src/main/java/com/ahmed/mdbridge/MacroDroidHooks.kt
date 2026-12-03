package com.ahmed.mdbridge

import android.content.ContentResolver
import android.provider.Settings
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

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
 *     this process only** and make that one key report MacroDroid's two
 *     accessibility components as enabled, so the Accessibility Service
 *     State constraint/trigger tell the truth from the bridge's
 *     perspective. Target verified in framework.jar (VERIFICATION.md #13).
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

    private const val KEY = "enabled_accessibility_services"

    // Flattened component names as stored in the secure setting
    // (package/class, ':'-separated list).
    private const val COMPONENT_MAIN =
        "com.arlosoft.macrodroid/com.arlosoft.macrodroid.triggers.services.MacroDroidAccessibilityServiceJellyBean"
    private const val COMPONENT_UI =
        "com.arlosoft.macrodroid/com.arlosoft.macrodroid.action.services.UIInteractionAccessibilityService"

    /**
     * OBSERVE-ONLY until Phase 6. Faking "accessibility service enabled"
     * without a working consumer seam would make MacroDroid believe a service
     * exists that it cannot call (DESIGN 3.1), so for now the hook only logs
     * (throttled) that the key was read and returns the stock value. Flip to
     * false only together with the Phase 6 seam.
     */
    private const val OBSERVE_ONLY = true

    fun install(lpparam: XC_LoadPackage.LoadPackageParam) {
        // Heartbeat first and only in the main process: it must exist even
        // if a hook below fails to resolve on a future MacroDroid build.
        if (lpparam.processName == lpparam.packageName) {
            Guard.wrap("MacroDroidHooks.heartbeat") { Heartbeat.start(lpparam.appInfo?.dataDir) }
        }
        hookSecureGetters()
        Log.app("Layer 1 installed: enabled_accessibility_services gate, observeOnly=$OBSERVE_ONLY")
    }

    private fun hookSecureGetters() {
        val hook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                Guard.wrap("MacroDroidHooks.secureGate") {
                    val key = param.args.getOrNull(1) as? String ?: return@wrap
                    if (key != KEY) return@wrap
                    if (OBSERVE_ONLY) {
                        val n = Throttle.tick("gate-read", 60_000L)
                        if (n >= 0) Log.app("observed read of $KEY (observe-only, value untouched, +$n since last line)")
                        return@wrap
                    }
                    param.result = withBridgeComponents(param.result as? String)
                }
            }
        }
        // Each getter is hooked on its own so one missing overload on a new
        // Android build cannot stop the other from being installed.
        // Settings.Secure.getString(ContentResolver, String)
        Guard.wrap("MacroDroidHooks.hook getString") {
            XposedHelpers.findAndHookMethod(
                Settings.Secure::class.java, "getString",
                ContentResolver::class.java, String::class.java, hook
            )
        }
        // Settings.Secure.getStringForUser(ContentResolver, String, int)
        Guard.wrap("MacroDroidHooks.hook getStringForUser") {
            XposedHelpers.findAndHookMethod(
                Settings.Secure::class.java, "getStringForUser",
                ContentResolver::class.java, String::class.java,
                Int::class.javaPrimitiveType, hook
            )
        }
    }

    /**
     * Returns the setting value with both MacroDroid components present,
     * preserving any other services the user genuinely has enabled.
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
