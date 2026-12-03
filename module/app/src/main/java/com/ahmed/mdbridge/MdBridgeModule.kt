package com.ahmed.mdbridge

import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.callbacks.XC_LoadPackage

/**
 * Module entry point (Vector / LSPosed).
 *
 * Scope (see AndroidManifest xposedscope):
 *  - `android`                -> system_server: the survival shield only
 *                                ([SystemServerShield], DESIGN.md section 4.3).
 *  - `com.arlosoft.macrodroid` -> MacroDroid's own process: the Layer-1 gates
 *                                ([MacroDroidHooks], DESIGN.md section 3).
 *
 * The MacroDroid APK itself is never modified (DESIGN.md section 1.1): the
 * stock, Play-signed app is adapted in memory, so an app update is a
 * compatibility event, not a rebuild.
 *
 * The kill-switch check is the FIRST statement that runs in any process
 * (DESIGN.md section 5.1 rule 8): if the flag file exists we install nothing
 * and the device behaves 100% stock.
 */
class MdBridgeModule : IXposedHookLoadPackage {

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        try {
            if (KillSwitch.isDisabled()) {
                Log.app("kill-switch flag present; installing nothing in ${lpparam.packageName}")
                return
            }
            // Logged in BOTH outcomes, in every process (review 2026-12-03):
            // File.exists() fails silently under an SELinux denial, so the
            // on-device kill-switch test reads these lines from the Vector
            // log to prove per-process whether the flag was actually seen.
            Log.app("kill-switch: flag absent; proceeding in ${lpparam.packageName}")
            when (lpparam.packageName) {
                "android" -> Guard.wrap("SystemServerShield.install") {
                    SystemServerShield.install(lpparam)
                }
                "com.arlosoft.macrodroid" -> Guard.wrap("MacroDroidHooks.install") {
                    MacroDroidHooks.install(lpparam)
                }
            }
        } catch (t: Throwable) {
            // Even the dispatcher itself is contained: a module bug must never
            // take down the host process, least of all system_server.
            Log.error("MdBridgeModule.handleLoadPackage", t)
        }
    }
}
