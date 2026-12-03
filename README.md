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
| **0 — Root foundation** | `kernelsu/` | Watchdog daemon (relaunches MacroDroid after an unvetoable SIGKILL, re-pins its `oom_score_adj`, keeps macro backups, notices a frozen app through the in-app heartbeat), silent grants (`pm grant` / `appops` / `cmd …`) for every permission MacroDroid used to beg for, Device Admin retirement |
| **1 — App-process bridge** | Vector module, scope `com.arlosoft.macrodroid` | Writes a liveness heartbeat for the watchdog. The `enabled_accessibility_services` settings seam is hooked but **observe-only** (logs, returns the stock value) until the Phase 6 consumer seams exist. The root input bridge (`su` shell, validated integer commands only) is built and unit-tested but **not wired in yet** (Phase 6) |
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
  installs zero hooks and the watchdog idles. A second, softer switch: while
  root has set the property `sys.mdbridge.veto_off` to `1`, the shield lets
  every force-stop through (needed to update or uninstall MacroDroid; it
  lasts until reboot and is logged once a minute). Creatable from recovery/adb:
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

**Local:** `gradle :app:assembleDebug` inside `module/` (Gradle 8.9, JDK 17 +
Android SDK 36; the repo has no Gradle wrapper, CI uses Gradle 8.9 as well).

**Install order (Phase 3, staged — do not skip the drill):**
1. Flash `kernelsu/` as a KernelSU module, reboot, confirm the watchdog log
   at `/data/local/tmp/mdbridge/watchdog.log`.
2. Take a manual copy of the `files/macros/` directory first (MacroDroid
   6.2.9 keeps macros there, not in `macros.json`), and after the first
   reboot check that `/data/adb/mdbridge-backup/` has a daily `macros-<day>/`
   backup (it stays empty until you create your first macro). Then test the
   rescue paths: KernelSU safe mode (R2, primary) and the `mdbridge.DISABLE`
   flag (reboot, confirm stock behaviour, delete the flag). Vector safe mode
   (R1) is unverified until drilled. See `docs/DESIGN.md` §5.
3. Install the Vector module APK. Enabling the `android` scope turns the
   shield on at the next reboot, so only do it after step 2 has passed. Reboot,
   confirm the `MDShield` / `MDBridge` lines in the Vector log (flag check,
   `family S1 installed`, heartbeat thread started).
4. Soak 24 h before any further hook family is added.

## Status

Phase 2 (this repo): framework verification complete, Layer 0 complete,
Layer 1 heartbeat complete and the settings gate built in observe-only mode, input bridge built but unused until Phase 6, Layer 2 family S1 complete. Nothing has run on the device yet.
See `BUILD-STATUS.md` for exactly what was validated locally and what only
CI / on-device testing can prove. Remaining phases (UI-op seams, event plane,
content plane) are sequenced in `docs/DESIGN.md` §6.
