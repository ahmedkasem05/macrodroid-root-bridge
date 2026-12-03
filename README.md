# MacroDroid Root Bridge

**Run MacroDroid on KernelSU root + Vector (LSPosed) — and nothing else.**

MacroDroid is an excellent automation engine with one structural weakness: it
leans on things that silently disappear — two Accessibility services that OEM
battery managers kill, a Device Admin, a notification-listener toggle, a
Shizuku channel, a helper app, and a pile of permission prompts. This project
removes every one of those dependencies and replaces them with two foundations
that cannot be toggled away: **KernelSU root** and **Vector (LSPosed)** —
plus root shell, which outranks every permission Android has.

Target device: **Poco F4 (munch), crDroid, Android 16**, KernelSU, Vector.
Target app: **MacroDroid 6.2.9** (`com.arlosoft.macrodroid`), stock and
Play-signed — **this project never modifies MacroDroid's APK**. All adaptation
happens in memory (Vector hooks) or beside the app (a KernelSU root daemon),
so a MacroDroid update is a compatibility event, not a rebuild.

## Architecture (three layers, least privilege first)

| Layer | Where | What it does |
|---|---|---|
| **0 — Root foundation** | `kernelsu/` | Watchdog daemon (relaunches MacroDroid after an unvetoable SIGKILL, re-pins its `oom_score_adj`, keeps macro backups), silent grants (`pm grant` / `appops` / `cmd …`) for every permission MacroDroid used to beg for, Device Admin retirement |
| **1 — App-process bridge** | Vector module, scope `com.arlosoft.macrodroid` | Satisfies MacroDroid's own "accessibility is on" gates (the `enabled_accessibility_services` settings seam), and routes UI operations to a root input bridge (`su` shell, validated integer commands only) |
| **2 — Survival shield** | Vector module, scope `android` (system_server) | Exactly three verified vetoes in `ActivityManagerService` — `forceStopPackage`, `forceStopPackageLocked`, `killBackgroundProcesses` — and only when the target is MacroDroid. Stops Ahmed's five aggressive app-killer KernelSU modules from force-stopping the engine or parking it in the stopped state |

Every weak dependency and its replacement is mapped in
[`docs/REPLACEMENT-MAP.md`](docs/REPLACEMENT-MAP.md) — including the one honest
loss: the **Fingerprint Gesture trigger has no root/hook equivalent** and is
declared out of scope rather than faked.

## Safety protocol (non-negotiable)

system_server hooks are held to the binding rules in
[`docs/DESIGN.md`](docs/DESIGN.md) §5. In short:

- **Total exception containment** — every hook body catches `Throwable`, logs,
  and falls through to stock behaviour. A hook may never throw into the host.
- **Fail-closed installation** — every hook target is resolved reflectively
  against the *running* framework; a signature mismatch installs **nothing**
  and logs. Verified beforehand against the actual `services.jar` /
  `framework.jar` from the target phone ([`docs/VERIFICATION.md`](docs/VERIFICATION.md)).
- **Kill-switch** — if `/data/local/tmp/mdbridge.DISABLE` exists, the module
  installs zero hooks and the watchdog idles. Creatable from recovery/adb:
  `adb shell su -c 'touch /data/local/tmp/mdbridge.DISABLE'`
- **Never-hook list** — no boot-path code, no `OomAdjuster`, no Binder
  internals, no other AMS methods. The shield touches exactly the doors the
  killers use.
- **Staged rollout** — one hook family per deployment, with a soak period.
  Layer 2 ships only after the rescue drill has been tested on the device.

## Repository layout

```
docs/        REPORT.md (Phase 1 RE) · DESIGN.md (architecture + safety)
             VERIFICATION.md (hook targets vs the phone's real framework)
             REPLACEMENT-MAP.md (every dependency -> its replacement)
kernelsu/    Layer 0: module.prop, service.sh (watchdog), grants.sh,
             post-fs-data.sh, uninstall.sh
module/      Layer 1+2: the Vector/LSPosed module (Kotlin, Xposed API 82)
             app/src/main/java/com/ahmed/mdbridge/
               MdBridgeModule.kt      entry point, kill-switch first
               Safety.kt              containment + logging chassis
               MacroDroidHooks.kt     Layer 1 (MacroDroid process)
               SystemServerShield.kt  Layer 2 (AMS veto family S1)
               RootInputBridge.kt     root-shell input injection
             local-test/              off-device JVM tests (kotlinc)
.github/     CI: builds + signs the module APK, zips the KernelSU module
```

## Build & install

**CI (recommended):** push to GitHub — the Actions workflow builds the Vector
module APK (release-signed if the `KEYSTORE_*` secrets are configured,
otherwise a debug-signed APK; either way it installs directly, no action
needed from the user) and a flashable zip of the KernelSU module, and uploads
both as artifacts (and to the GitHub Release on tags).

**Local:** `./gradlew :app:assembleDebug` inside `module/` (needs JDK 17 +
Android SDK 36).

**Install order (Phase 3, staged — do not skip the drill):**
1. Flash `kernelsu/` as a KernelSU module, reboot, confirm the watchdog log
   at `/data/local/tmp/mdbridge/watchdog.log`.
2. Test the rescue path: create the `mdbridge.DISABLE` flag, reboot, confirm
   stock behaviour, delete the flag.
3. Install the Vector module APK, enable it in Vector with scope
   `com.arlosoft.macrodroid` + `android`, reboot, confirm `MDShield` /
   `MDBridge` lines in the Vector log.
4. Soak 24 h before any further hook family is added.

## Status

Phase 2 (this repo): framework verification complete, Layer 0 complete,
Layer 1 settings gate + input bridge complete, Layer 2 family S1 complete.
See `BUILD-STATUS.md` for exactly what was validated locally and what only
CI / on-device testing can prove. Remaining phases (UI-op seams, event plane,
content plane) are sequenced in `docs/DESIGN.md` §6.
