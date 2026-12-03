# MacroDroid on Root + Vector Only — Architecture & Safety Design

**Phase 1 design document** (companion to `REPORT.md`). Target: MacroDroid 6.2.9 (`com.arlosoft.macrodroid`, vc 1502000009) on Poco F4 (munch), crDroid / Android 16, KernelSU, Vector (LSPosed).
**Goal:** MacroDroid depends on exactly two privileged foundations — **KernelSU root** and **Vector (LSPosed)** — and on nothing else that can silently disappear: no Accessibility enablement, no notification-listener toggle, no device admin, no battery-whitelist begging, no per-permission user trips.
**Non-goal for this phase:** no hook code exists yet. This document is the contract that code must satisfy.

---

## 1. Architectural principles (decided before any hook is chosen)

1. **The stock APK is never modified.** MacroDroid stays Play-signed and updatable; all adaptation happens in memory (Vector) or beside the app (root daemon). This deletes the entire re-signing/integrity problem class (REPORT B4) and means a MacroDroid update is a *compatibility* event, not a *rebuild* event.
2. **App-process first, system_server last.** Every capability is assigned to the *least privileged layer that can implement it*: (a) MacroDroid-process hooks (a crash there crashes one app), then (b) root daemon work (a crash there crashes a shell script), then (c) system_server hooks (a crash there is a watchdog reboot — the failure Ahmed correctly fears). system_server hooks are used **only** where no lower layer can do the job (force-stop veto, freezer veto, low-latency foreground events).
3. **Every hook is fail-open toward the stock behaviour.** If our code is unsure, the device must behave exactly like unmodified crDroid. A missed automation is acceptable; a destabilised phone is not.
4. **One hook family per deployment step, with a soak period** (§6). Never two new system_server hook families in the same build.
5. **Everything is reversible from outside the running system** — from KernelSU manager, from `adb` in recovery, or by a flag file — without needing Android to boot successfully (§5.3).

---

## 2. Layer 0 — Root foundation (KernelSU), no hooks at all

A KernelSU module (`macrodroid-root-bridge`) providing:

- **`service.sh` watchdog daemon** (§4.3): a `while true; do …; sleep 15; done` shell loop running as root from late-start service. Duties: ensure MacroDroid process is alive (relaunch via `am start-foreground-service` if dead), re-apply grants after package updates, and watch for a frozen/wedged MacroDroid. Two distinct heartbeats, opposite directions: the watchdog maintains its OWN heartbeat file (`/data/local/tmp/mdbridge/heartbeat`) proving the *script* is alive; the *app* heartbeat (`files/mdbridge-heartbeat` inside MacroDroid's own data dir) is written by Layer 1 (§3) and READ by the watchdog — a live PID with a stale app heartbeat (>90 s, two consecutive checks, detection armed only after a first fresh beat) is logged as frozen/wedged and poked via `am start-foreground-service`.
- **Silent grants at boot and after every MacroDroid update** (replaces every Group-2 user trip in REPORT B3):
  `pm grant` for the runtime permissions the user's macros actually use; `appops set` for `SYSTEM_ALERT_WINDOW`, `GET_USAGE_STATS`, `WRITE_SETTINGS`; `cmd notification allow_listener` for MacroDroid's `NotificationService`; `cmd deviceidle whitelist +com.arlosoft.macrodroid`; `cmd appops set --uid com.arlosoft.macrodroid SCHEDULE_EXACT_ALARM allow` (and the `cmd alarm` path where applicable). Grants are idempotent and logged to `/data/local/tmp/mdbridge/grants.log`.
- **Macro backup hook:** the daemon keeps a rolling daily copy of the macro store — in 6.2.9 the `files/macros/` directory (verified on-device 2026-12-03; not a single `macros.json` file, which the first backup implementation wrongly assumed and so never fired) — in `/data/adb/mdbridge-backup/`, because the survival work below deliberately fights other modules, a data safety net comes first.

Layer 0 alone already removes: device admin (retire it — lock via `input keyevent 26`), battery-whitelist prompts, usage-stats prompts, overlay prompts, listener-toggle trips. **No accessibility replacement has happened yet at this layer** — that is Layers 1–2.

## 3. Layer 1 — Vector module scoped to MacroDroid's own process

Scope: `com.arlosoft.macrodroid` only. Blast radius of any bug: MacroDroid crashes, phone is fine. This layer has three jobs:

### 3.1 Satisfy the app's own "accessibility is on" gates (REPORT B2.4)

| Gate | Mechanism | Layer-1 countermeasure | Difficulty |
|---|---|---|---|
| Singleton liveness (`…JellyBean.E != null`, `UIInteractionAccessibilityService.G != null`) | Field reads across consumers | Do **not** fake the fields (a fake service object would explode on first real call). Instead, intercept at the *consumer seams* (§3.2) so no consumer ever dereferences the null singleton for a bridged feature; for un-bridged features, leave behaviour stock | Medium — the seam count is small (B2.4) |
| `Settings.Secure "enabled_accessibility_services"` reads (2 classes: `AccessibilityServiceStateConstraint`, `SetDigitalAssistantAction`) | Direct settings read inside the app process | Hook `Settings.Secure.getString(ContentResolver, String)` **in MacroDroid's process only**: when the key is `enabled_accessibility_services`, return a value that includes MacroDroid's two component names. The Accessibility Service State constraint/trigger then report "on" truthfully *from the bridge's perspective* | **Easy** — app-process, single well-known API |
| Picker-UI gating & nags (`KeepAccessibilityServicesRunningActivity`, `AccessibilityInfoActivity`, info-descriptor prompts) | UI flow | Hook the specific prompt/launch sites so the "enable accessibility" flows are suppressed for bridged features; leave the activities themselves intact (they're harmless if never launched) | Easy–Medium; cosmetic, can lag the functional work |

### 3.2 Replace the data plane at the consumer seams

The decisive evidence from REPORT B2: MacroDroid's accessibility consumption is **concentrated**, not diffuse. The bridge therefore hooks *consumers*, not the framework:

| Call-site family (evidence) | Bridge behaviour | Feasibility |
|---|---|---|
| `UIInteractionAction` → `UIInteractionAccessibilityService` companion/statics: **coordinate ops** (Click/Gesture/Scroll/PinchZoom/TwoFingerRotate at X,Y; PressBack/PressEnter; global actions) | Translate to Layer-2 input injection (§4.1) via IPC; return success to the action | **High** — pure coordinate math, no node tree needed |
| Same seam: **node-targeted ops** (click by text / view-id, set-text, copy/cut/paste on a node) | Route to the root UiAutomation helper (§4.4): query node tree → resolve target → inject at node bounds / perform node action through UiAutomation's `AccessibilityNodeInfo.performAction` in the helper's process | **Medium–Hard** — works, but latency (~50–300 ms/query) and Android 16 UiAutomation-as-root quirks must be validated; this is the hardest family and is scheduled last |
| `TakeScreenshotAction`, `ReadScreenshotContentsAction`, main-service screenshot pipeline (`j(...)`/`k(...)`) | Replace the `takeScreenshot` source with Layer-2 capture (`SurfaceControl` screenshot via root helper / `screencap` fallback) delivered as a `Bitmap` at the same seam; MacroDroid's own downstream OCR/processing code runs unchanged | **Medium** — the seam returns bitmaps, which are easy to fabricate honestly |
| `ScreenContentTrigger` → `QueryUiService` → node tree | Feed from §4.4 helper snapshots (polled at the trigger's own cadence, cached ≤1 s) | **Medium–Hard** (same dependency as node-targeted ops) |
| `KeyboardOpenCloseTrigger` reading singleton `E` | Substitute state from Layer 2 (InputMethodManager service events / WMS input-method window visibility) delivered over the bridge IPC | Medium |
| Foreground-app state (main service's `TYPE_WINDOW_STATE_CHANGED` tracking; current-app magic text) | Layer 2 supplies foreground package/activity stream (§4.2); Layer 1 writes it into the same fields the service would have maintained | **High** |
| `VolumeButtonTrigger` (was `onKeyEvent` key filtering) | Root daemon or Layer-2 input pipeline observes volume keys via `getevent`/InputManager hook and signals Layer 1 | Medium — `getevent` as root is hook-free and preferred for v1 |
| `FingerprintGestureTrigger` | **Honest loss (v1):** fingerprint-gesture callbacks exist only inside the accessibility framework. No root/hook equivalent on this device. Feature is declared out-of-scope; macros using it keep needing the real service | **Not feasible** — stated plainly |
| BeanShell/Java facade `AccessibilityServiceAccessImpl` | Re-point the facade's backing from the two services to the bridge (it already abstracts both behind one interface — REPORT B2.3). Node-returning methods serve helper snapshots (§4.4); action methods route like the UI Interaction seam | Medium — the interface is a gift: one class to adapt |

### 3.3 Bridge IPC (Layer 1 ↔ Layer 2 ↔ daemon)

- Transport: **Unix-domain socket** in the abstract namespace (`@mdbridge`) created by the root daemon, plus a fallback file-based command queue under `/data/local/tmp/mdbridge/` (world-writable dir, app-readable) for the system_server→app direction where socket policy (SELinux) may bite. All messages are small, length-prefixed, versioned. **No Binder service registration into system_server** (adding a service to ServiceManager from a hook is a boot-path risk and is banned in v1).
- Authentication: the socket accepts only UIDs `0`, `1000`, and MacroDroid's UID (checked via `SO_PEERCRED`). The bridge must never become a generic "any app can inject input" hole — input injection is exposed *only* as MacroDroid-shaped operations (tap at coords, swipe, key), never as a raw shell.

## 4. Layer 2 — Vector hooks in `system_server` (`android` scope)

**Entry rule:** a capability graduates to Layer 2 only if §2–§3 provably cannot do it. The full v1 Layer-2 surface is **four hook families**, each independently gated by the kill-switch (§5.3) and deployed one at a time (§6):

### 4.1 Input injection provider (no hook — deliberately)

Input injection does **not** need a system_server hook: the root daemon can inject via `cmd input` / direct `InputManager` calls from a root `app_process` helper, and MacroDroid *itself* already injects touches as root (`ReplayTouchesService`, REPORT B1). v1 therefore implements injection in the **root UiAutomation/input helper** (§4.4), keeping system_server untouched for this. *If* latency proves unacceptable, the fallback hook is `com.android.server.input.InputManagerService.injectInputEventInternal(InputEvent, int, int)` (Android 16 AOSP) — inject-and-return-true for bridge-originated events only. Failure mode if the signature differs on crDroid's build: hook installation must **fail closed** (skip + log), never partially install.

### 4.2 Foreground-window event source (one hook family, read-only)

- Target (A16 AOSP, to be re-verified against Ahmed's services.jar): `com.android.server.wm.ActivityTaskManagerService` focus/resume notifications — practically, hook the point where the focused task changes (e.g. `ActivityTaskSupervisor`/`WindowManagerService` `updateFocusedWindowLocked` family, or ATMS's `setResumedActivityUncheckLocked`). The hook **only reads** (package name of the newly focused root task) and posts it to the bridge queue. It never alters return values, never blocks, and does no I/O on the calling thread (hands off to a pre-created single-thread executor owned by the module; if the executor is dead, drop the event).
- Failure mode: a missed foreground event (a trigger fires late/never) — annoying, never fatal. This is the model citizen of system_server hooks: read-only, allocation-light, no control-flow change.

### 4.3 AMS protection shield (the survival hooks — highest care)

Ahmed's suspected "five aggressive app-killing modules" were identified on-device on 2026-12-03: the KernelSU modules Frosty - Battery Saver, Universal GMS Doze, Disable Unwanted Google Play Service and Disable Google Analytics (all GMS/doze-focused, indirect risk only), plus two apps — Thanox Pro (**no profile configured for MacroDroid: dormant**) and HyperCool (cooler-style background kills; the one plausible active killer, through the force-stop / killBackgroundProcesses doors S1 vetoes). Their plausible kill vectors, and the counter for each:

| Kill vector | Mechanism | Countermeasure | Layer |
|---|---|---|---|
| `am force-stop com.arlosoft.macrodroid` (scripted or via killer app calling AMS) | AMS `forceStopPackage` — kills processes **and** parks the package in the *stopped* state (components won't restart until explicit user start) | **Hook `com.android.server.am.ActivityManagerService.forceStopPackage(String, int)`** (and the `forceStopPackageLocked` internal in `ActivityManagerService`/`ProcessList` on A16 — exact target fixed during Phase 2 verification): if package == MacroDroid → log + return without delegating. Because the whole path is vetoed, the stopped-state flag is never set | Layer 2 — hook family S1 |
| `ActivityManager.killBackgroundProcesses` / `killAllBackgroundProcesses` from killer apps | AMS kill path → `ProcessList.killPackageProcessesLocked` | Same family: veto in `ActivityManagerService.killBackgroundProcesses(String)` when target is MacroDroid | Layer 2 — S1 |
| Cached-app **freezer** (Android's own + modules that freeze) | `com.android.server.am.CachedAppOptimizer.freezeAppAsyncLSP(ProcessRecord)` / `useFreezer` | Hook family S2: skip freeze when `ProcessRecord.info.packageName` == MacroDroid. Fallback if S2 is deferred (IMPLEMENTED in Layer 0): the watchdog reads the Layer-1 app heartbeat from MacroDroid's files dir; a live PID with a heartbeat stale >90 s on two consecutive checks is logged as frozen/wedged and poked by starting the FGS | Layer 2 — S2 (deferrable) |
| **Direct SIGKILL from a root shell** (`kill -9 <pid>`, `/proc` games, KernelSU module service scripts) | Kernel signal — **no Java hook in system_server can veto this, and this design will not pretend otherwise** | **Watchdog (Layer 0):** the KernelSU `service.sh` loop checks MacroDroid's PID + heartbeat every ~15 s and relaunches (`am start-foreground-service -n com.arlosoft.macrodroid/.MacroDroidService`) on death. Worst-case automation gap ≈ one watchdog interval + service start (~15–20 s). Also: process death does **not** lose macros (store is on disk, REPORT B1) | Layer 0 |
| `pm disable` / `pm suspend` by a killer module | PackageManagerService state change | Optional hook family S3 (PMS `setApplicationEnabledSetting`) — **only if** a killer module is observed using it; do not build speculatively | Layer 2 — S3 (conditional) |
| OOM / LMK pressure | `oom_score_adj` for a cached FGS app | **Not** hooked (OomAdjuster is on the never-hook list, §5.4). Root-level instead: watchdog re-pins `oom_score_adj` of the live PID to `-900` after each (re)start, and deviceidle whitelist (Layer 0) keeps it out of the cached bucket in practice | Layer 0 |
| MacroDroid's own process being swiped from Recents | `onTaskRemoved` | Stock app already handles this; watchdog is the backstop | — |

**Recommended combination (the answer to "solve the killer modules"):** **S1 (force-stop/kill veto) + Layer-0 watchdog (SIGKILL answer) + deviceidle whitelist**, with S2 (freezer veto) added in a later phase only if the watchdog's thaw path proves too slow in practice, and S3 only on evidence. Rationale: the veto stops the *state damage* (stopped flag) that a watchdog alone cannot undo, and the watchdog covers the *unvetoable* signal path that hooks alone cannot stop. Neither half suffices alone; together they cover every vector we can enumerate. **Residual risks, honestly:** (a) a killer module that *uninstalls* or data-wipes the package defeats everything except the Layer-0 backup — out of scope, and detectable in watchdog logs; (b) a module that kills the *watchdog itself* (it is a shell loop in a KernelSU module — another module could target it) degrades us to S1-only until reboot; mitigation: watchdog also registers as a `post-fs-data`/`service` pair; a user-visible alarm from the module's app-process side if the watchdog heartbeat goes stale is only a *possible* extra — reading `/data/local/tmp` from the app domain carries the same unproven SELinux question as the kill-switch flag (§5.3), so it is not relied on; (c) during the ~15 s watchdog gap, time-critical triggers are missed — irreducible without moving trigger evaluation into system_server, which §4.5 rejects for v1.

### 4.4 Root UiAutomation helper (the content plane — not a hook)

For node trees (click-by-text, screen-content trigger), the design uses Android's own `UiAutomation` from a **root `app_process` helper** (the technique used by scrcpy-class tools): the KernelSU daemon starts the helper on demand; it connects UiAutomation with the shell/root identity, serves `getRootInActiveWindow()` snapshots (serialised to a compact node list: text, view-id, class, bounds, clickable/editable flags) over the bridge socket, and executes node actions by bounds-center injection (§4.1) or `performAction` where UiAutomation allows. MacroDroid's own node-tree statics (REPORT B2.2) are *not* reused — Layer 1 translates helper snapshots into the answers its seams need. Known risks to validate in its phase: UiAutomation session exclusivity (it conflicts with a *real* accessibility service being connected — acceptable: our end state has none), screenshot-API interplay, and Android 16 hidden-API enforcement for `app_process` (root bypasses most, but this must be proven on crDroid, not assumed).

### 4.5 Explicitly rejected for v1: moving trigger evaluation into system_server

Tempting ("the engine can never die if it lives in system_server") and rejected: it means re-implementing MacroDroid's macro runner against framework internals, couples every MacroDroid update to framework surgery, and puts macro *logic* (loops, waits, user macros of arbitrary complexity) on the one process that must never hang. The watchdog + shield achieves the survival goal with two orders of magnitude less risk. Revisit only if Phase-4 soak data shows the watchdog gap is a real-world problem for Ahmed's actual macros.

## 5. SAFETY PROTOCOL for system_server work (binding rules)

Ahmed's constraint, verbatim in intent: *one small mistake in system_server = bootloop; the error is counted.* These rules are therefore not advice — a hook that violates any of them does not ship.

### 5.1 Code rules for every system_server hook

1. **Total exception containment.** Every hook callback body is wrapped in `try { … } catch (Throwable t) { log(t); }` and, for before-hooks, falls through to the original method; for after-hooks, never touches the result on the error path. No hook may declare or propagate *any* exception into framework code.
2. **Never block.** No I/O, no locks shared with app processes, no sleeps, no Binder calls into other processes, no waiting on futures — on any thread that entered from framework code. Work is handed to the module's own executor or dropped.
3. **Never change semantics you don't own.** v1 hooks may only: (a) veto calls whose *sole* target is MacroDroid's package, (b) observe and copy primitive data out. No return-value editing for other packages, no argument mutation, ever.
4. **Identity check before anything.** Each veto compares against the constant `com.arlosoft.macrodroid` *and* verifies the caller isn't being spoofed into vetoing something else (package name comes from the AMS argument, not from caller-supplied extras).
5. **Fail-closed installation.** Hook installation resolves every target class/method reflectively at install time against the *running* framework. If any signature is missing/different → install **nothing** from that family, log `MD-SHIELD: family S1 NOT installed (signature mismatch)`, and continue. A half-installed shield is worse than none.
6. **No static state that can corrupt.** Module state in system_server is limited to: immutable config loaded once, one executor, one logger. No caches of `ProcessRecord`/Binder objects across calls (stale framework objects are a classic crash source) — re-derive from arguments on every call.
7. **Logging discipline.** Log to a dedicated tag (`MDShield`) at most a few lines per event, rate-limited; a log-spamming hook in a hot path can itself wedge system_server via logd backpressure.
8. **Kill-switch check at install time** (§5.3) is the *first* statement of the module's system_server entry point.

### 5.2 Build/version rules

9. **Hooks are written against Ahmed's exact framework, not against "Android 16" in the abstract.** crDroid patches AOSP; method signatures in `services.jar` on *his* build are the only ground truth. Before any Layer-2 code is finalised, Phase 2 must extract from his phone: `/system/framework/services.jar` (+ `framework.jar`), `ro.build.fingerprint`, crDroid version, Vector version — and every target in §4 must be re-verified against that decompiled `services.jar`. A crDroid OTA invalidates Layer 2 until re-verified (the fail-closed rule #5 makes an invalidated build a *no-op*, not a bootloop — that is the point of the rule).
10. **MacroDroid updates** are handled the same way on the Layer-1 side: seams are resolved reflectively per the 6.2.9 map (REPORT B2) and re-verified after each MacroDroid update; a mismatch disables the affected seam only.

### 5.3 Remote kill-switch & rescue paths (must exist *before* the first system_server build is installed)

- **Rescue ladder (ordered; revised in the 2026-12-03 review).** The load-bearing rescue is a modules-off boot, NOT the flag file:
  - **R2 — KernelSU safe mode (PRIMARY, documented upstream):** booting with KernelSU's volume-key safe-mode gesture disables all KernelSU modules (the killers *and* Layer 0) for that boot. The exact gesture on Ahmed's build is proven by the pre-install drill, not assumed.
  - **R1 — Vector safe mode (UNVERIFIED until drilled):** Vector is an LSPosed fork and is *expected* to inherit the framework's volume-key safe mode (all Vector modules off for one boot), but this has NOT been verified on Ahmed's build. It stays marked unverified in this document until Ahmed has physically booted it once with the modules off, before the shield is ever installed.
  - **R3 — module disable from a safe boot:** with the system up and modules off, disable or uninstall `com.ahmed.mdbridge` in the Vector manager (or `adb shell pm disable com.ahmed.mdbridge`), then reboot normally.
  - **R4 — recovery:** with `/data` mounted from recovery/adb, renaming/flagging the module dir under `/data/adb/modules/` disables the root half, and the module APK can be removed.
- **Flag file (secondary layer, NOT the rescue plan):** if `/data/local/tmp/mdbridge.DISABLE` exists at boot, the module installs **zero** hooks (checked before any other install logic), and the Layer-0 watchdog idles. Creating it needs only root shell: `adb shell su -c 'touch /data/local/tmp/mdbridge.DISABLE'`. **Caveat (2026-12-03 review):** `File.exists()` fails *silently* under an SELinux denial, and `/data/local/tmp` (shell_data_file) may be unreadable from system_server and is almost certainly unreadable from MacroDroid's app domain — so the flag is only trusted where a test has proven the read. The module logs the flag check's outcome in BOTH directions in every process; the on-device test reads those lines from the Vector log (flag set → reboot → expect "installing nothing" per process) before the flag is relied on for that process. The watchdog (root domain) reads it reliably.
- **Veto suspend for MacroDroid updates/uninstall:** the S1 veto is package-wide (it also blocks the Settings Force Stop button — at the AMS seam there is no caller identity to distinguish Ahmed from a killer script). Supported procedure: `adb shell su -c 'setprop sys.mdbridge.veto_off 1'` → update/uninstall MacroDroid → `adb shell su -c 'setprop sys.mdbridge.veto_off 0'`. The hook re-reads the property every 5 s, allows calls while it is set, and re-logs "veto OFF by property" every minute so a forgotten property cannot silently leave the shield off. Fallback: flag file + reboot (hooks never install), update, delete flag, reboot.
- **Full removal:** uninstalling the Vector module APK + the KernelSU module returns the device to 100% stock behaviour; MacroDroid itself was never modified (§1.1), so there is nothing to "un-patch".
- **Pre-flight checklist (run before every Layer-2 deployment):** ☐ macros exported (the `files/macros/` directory copied off-device) ☐ Layer-0 backup present ☐ boot image for this crDroid build available (KernelSU rescue) ☐ `adb` reachable ☐ safe-mode drill passed (R2, and R1 if it is to be relied on) ☐ kill-switch flag read proven per process from the module's both-outcome log lines (create → reboot → read the Vector log → delete) ☐ previous known-good module APK kept on device for rollback ☐ logcat capture running during first boot (`adb logcat -b all | grep -i mdshield` from a second shell).

### 5.4 The NEVER-HOOK list (v1, no exceptions without a new design review)

- Anything on the **boot critical path**: `SystemServer.run`/`startBootstrapServices` internals, `SystemServiceManager.startService`, Zygote fork/select paths, `Watchdog` itself.
- **`OomAdjuster`** (`computeOomAdjLSP` and friends) — runs constantly; a slow or throwing hook here degrades the whole device and can trip the watchdog. OOM concerns are handled at Layer 0 (§4.3).
- **`ActivityManagerService.onTransact` / Binder internals / `ProcessRecord` lifecycle constructors** — too central, too hot.
- **`InputDispatcher` native paths** and `WindowManagerService` layout/relayout paths — observation points were chosen in §4.2 precisely to avoid these.
- **`PackageManagerService` install/delete paths** (only the narrow enable-setting veto in S3 is even *conditionally* allowed, and only with evidence).
- **Any method of `com.android.server.am.ActivityManagerService` other than the two named veto targets** — AMS is the heart of system_server; the shield touches exactly the two doors the killers use and nothing else.

### 5.5 Testing gates per hook family

Static signature verification against his `services.jar` → unit-style install test on a *secondary* boot (install module, reboot, confirm `MD-SHIELD` install log + zero `system_server` crashes in `logcat`/tombstones for 1 h of normal use) → 24 h soak with the family live → only then is the next family started. Any `system_server` tombstone mentioning the module = automatic rollback + the family goes back to design.

## 6. Phased implementation plan (dependency order, riskiest last)

| Phase | Builds | Layer | Risk | Exit criteria |
|---|---|---|---|---|
| **2 — Ground truth** | Extract `services.jar`/`framework.jar` + build fingerprint from Ahmed's phone; verify every §4 target signature; re-verify Layer-1 seams against MacroDroid 6.2.9 smali map; stand up the kill-switch + rescue runbook and *test the rescue path itself* | — | None (read-only) | Signature dossier signed off; rescue drill passed on the real device |
| **3 — Root foundation** | KernelSU module: watchdog daemon, silent grants, macros backup, device-admin retirement | 0 | Low (shell, no hooks) | MacroDroid survives manual `kill -9` (auto-relaunch ≤ ~20 s) and a package update with all grants intact |
| **4 — Survival shield** | AMS veto family **S1 only** (force-stop + killBackgroundProcesses) | 2 | **High** (first system_server hook) | `am force-stop` from a killer module no longer stops MacroDroid; 24 h soak, zero system_server tombstones |
| **5 — Layer-1 gates** | `enabled_accessibility_services` read hook (app process), nag suppression, Accessibility-State constraint truthfulness | 1 | Low (app process only) | App reports accessibility "on"; no settings trip needed |
| **6 — Action plane (coordinates)** | Bridge IPC + root input helper for coordinate UI ops + global actions (Back/Home/Recents/keys) + screenshot source replacement | 0+1 | Medium | UI Interaction coordinate macros run with accessibility **off**; screenshot actions work |
| **7 — Event plane** | Foreground-app stream (daemon polling `dumpsys`/ATMS usage first; §4.2 read-only hook only if polling latency is unacceptable), volume-key via `getevent`, keyboard state | 0+1(+2) | Medium | App-launched / volume / keyboard triggers fire with accessibility off, latency measured vs stock |
| **8 — Content plane** | Root UiAutomation helper: node snapshots → Screen Content trigger, click-by-text/view-id, set-text, Java facade re-pointing | 0+1 | **Highest functional risk** (not boot risk — complexity/stability risk) | Text-targeted macros pass a fixed test suite; documented latency budget |
| **9 — Freezer veto + hardening** | S2 freezer veto *if still needed* after Phases 3–4 data; S3 only on evidence; MacroDroid-update & crDroid-OTA re-verification tooling; final decommissioning checklist (remove accessibility enablement, device admin, helper app if unused) | 2 | High | Full macro regression suite green with **zero** special accesses enabled in Android settings |

**Ordering logic:** survival (3–4) before features, because a dead engine makes every later phase untestable; app-process work (5) before system_server event work (7); the content plane (8) — the only genuinely hard engineering — comes last, when everything beneath it is proven, and it can fail without endangering the phone or the earlier wins. If Phase 8 proves unstable on crDroid/Android 16, the documented fallback is to keep *only* the content plane on MacroDroid's real accessibility service while everything else stays root/Vector — a partial victory that still removes ~90% of the fragility Ahmed complained about.

## 7. Top risks & mitigations (summary)

| # | Risk | Mitigation |
|---|---|---|
| 1 | system_server hook crash → bootloop | §5.1 containment + fail-closed install + one-family-at-a-time + kill-switch + rescue drill *before* first install (§5.3, §5.5) |
| 2 | crDroid build differs from AOSP signatures | Phase 2 ground-truth extraction; rule #5 turns mismatch into no-op, not crash |
| 3 | Killer module SIGKILLs the process (unvetoable) | Watchdog relaunch + on-disk macro store; gap ~15–20 s, stated honestly (§4.3) |
| 4 | Killer module kills the watchdog | Watchdog duplicated across KernelSU boot stages (post-fs-data lock clearing + late-start service); an in-app staleness alarm is unproven (SELinux, §4.3b) and not relied on |
| 5 | UiAutomation-as-root unstable on Android 16 | Phase 8 isolation; fallback keeps content plane on the real service (§6) |
| 6 | Bridge becomes a privilege-escalation hole for other apps | UID-checked abstract socket, MacroDroid-shaped operations only, no shell passthrough (§3.3) |
| 7 | MacroDroid update reshuffles seams | Reflective seam resolution + per-seam disable; stock APK untouched so worst case = stock behaviour (§5.2 #10) |
| 8 | Fingerprint Gesture trigger has no replacement | Declared out-of-scope up front (§3.2) — the one honest loss |
