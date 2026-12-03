# VERIFICATION.md — Framework Ground Truth for Hook Targets

**Phase 2, Step A.** Every `system_server` hook target named in `DESIGN.md` was checked
against the **actual framework jars extracted from Ahmed's phone** (Poco F4 `munch`,
crDroid, Android 16) — not against AOSP sources. Method: `dexdump` class/method
inventory of the dex files inside the jars; each signature below was read from the
dex of the jar itself.

## Source files (as uploaded by Ahmed, 2026-12-03)

| File | Size (bytes) | SHA-256 |
|---|---|---|
| `services.jar` (his `/system/framework/services.jar`) | 22,961,822 | `29db584bc1f09a4f7fb4d9db4f8b3f0e02609d70f2b57bdae702a13f2a1da553` |
| `framework.jar` (his `/system/framework/framework.jar`) | 44,381,000 | `9cc096c238eed8705e544602dfebbb6cbb52760d73ff398cb4a426257ff514f4` |
| `framework-res.apk` | 33,038,963 | `1b4e4ecd572e25b6893cbd3c8273d21205772f99e15931fabe206d730f2bf8b2` |

`services.jar` contains 3 dex files; `framework.jar` contains 6. All classes below
were located in those dexes and their method tables read directly.

## Build identity — read this before trusting any version label

- `ro.build.fingerprint` on the phone reports
  `POCO/munch_global/munch:13/RKQ1.211001.001/V816.0.12.0.ULMMIXM:user/release-keys`
  — the **stock MIUI / Android 13** fingerprint. crDroid on `munch` **spoofs** this
  value (standard practice for Play Integrity / certification). **The fingerprint
  must never be used to infer the framework version.** It says nothing about the
  code in the jars.
- `ro.build.display.id` reports `BP4A.251205.006 release-keys` — an **Android 16**
  build id (BP4A base, December 2025), consistent with the crDroid Android 16 claim.
- **Sole ground truth for hook signatures: the uploaded jars themselves.** Every
  verdict below comes from those files, per the DESIGN.md §5.2 rule #9.

## Verdicts — `services.jar`

### Family S1 — AMS force-stop / kill veto (DESIGN §4.3) — the only Layer-2 family built in this phase

| # | DESIGN.md target | Found in this build | Verdict |
|---|---|---|---|
| 1 | `com.android.server.am.ActivityManagerService.forceStopPackage(String, int)` | `ActivityManagerService.forceStopPackage(Ljava/lang/String;I)V`, PUBLIC, in `services.jar` classes.dex | **CONFIRMED** — exact class, name, signature |
| 2 | AMS internal `forceStopPackageLocked` | `ActivityManagerService.forceStopPackageLocked(Ljava/lang/String;ILjava/lang/String;)V`, PUBLIC FINAL (plus two boolean-returning overloads `(String,boolean×6,int,String,int[,int])Z` which are **not** hooked) | **CONFIRMED** — the `(String, int, String)` void overload exists exactly |
| 3 | `ActivityManagerService.killBackgroundProcesses(String)` | `ActivityManagerService.killBackgroundProcesses(Ljava/lang/String;I)V`, PUBLIC — an extra `int` (userId) parameter vs the DESIGN text | **CONFIRMED with corrected signature** `(String, int)` — the exact signature was read from the dex; the module hooks the corrected form |
| 4 | (bonus, not in DESIGN) | `ActivityManagerService.killAllBackgroundProcesses()V` and `forceStopPackageEvenWhenStopping(String, int)V` also exist | Noted only — **not hooked** (never-hook discipline: only the doors the killers are known to use) |
| 5 | `ProcessList.killPackageProcessesLocked` (named in DESIGN §4.3 as the kill-path internal) | No method of that name. The build has `ProcessList.killPackageProcessesLSP(Ljava/lang/String;IIIIILjava/lang/String;)Z` and `killPackageProcessesLSP(Ljava/lang/String;IIIZZZZZZIILjava/lang/String;)Z` | **CHANGED — renamed** (`Locked` → `LSP` suffix). **Removed from the hook plan**: the AMS-level vetoes (#1–#3) sit above this internal and are sufficient; hooking deeper adds risk without coverage |

### Family S2 — Freezer veto (DESIGN §4.3, deferred to Phase 9)

| # | DESIGN.md target | Found in this build | Verdict |
|---|---|---|---|
| 6 | `com.android.server.am.CachedAppOptimizer.freezeAppAsyncLSP(ProcessRecord)` | `CachedAppOptimizer.freezeAppAsyncLSP(Lcom/android/server/am/ProcessRecord;)V`, PUBLIC; also a `(ProcessRecord, long)` FINAL overload and `freezeAppAsyncInternalLSP(ProcessRecord, long, boolean)` | **CONFIRMED** — signature exactly as designed (still deferred per plan; watchdog thaw is v1) |
| 7 | `CachedAppOptimizer.useFreezer` | `useFreezer()Z`, PUBLIC | **CONFIRMED** |

### Input injection fallback (DESIGN §4.1 — fallback only, root helper is v1)

| # | DESIGN.md target | Found in this build | Verdict |
|---|---|---|---|
| 8 | `com.android.server.input.InputManagerService.injectInputEventInternal(InputEvent, int, int)` | No method of that name. The build has `InputManagerService.injectInputEvent(Landroid/view/InputEvent;I)Z` and `injectInputEventToTarget(Landroid/view/InputEvent;II)Z` (both PUBLIC) | **CHANGED — renamed**: the 3-arg form is `injectInputEventToTarget`. Not hooked in v1 (root-helper injection is the design); if the fallback is ever built, it must target `injectInputEventToTarget` |

### Foreground-event source (DESIGN §4.2 — Phase 7 decision point)

| # | DESIGN.md target | Found in this build | Verdict |
|---|---|---|---|
| 9 | `ActivityTaskManagerService.setResumedActivityUncheckLocked` | No method of that name on ATMS. The build has `ActivityTaskManagerService.setLastResumedActivityUncheckLocked(Lcom/android/server/wm/ActivityRecord;Ljava/lang/String;)V`, PUBLIC | **CHANGED — renamed** (`setLastResumedActivityUncheckLocked`). Recorded for Phase 7; daemon polling remains the v1 plan, so nothing is hooked now |

### Family S3 — PMS enable/disable veto (DESIGN §4.3, conditional, evidence-only)

| # | DESIGN.md target | Found in this build | Verdict |
|---|---|---|---|
| 10 | `PackageManagerService.setApplicationEnabledSetting` | Not a method of `PackageManagerService` itself. It exists on the Binder implementation class: `PackageManagerService$IPackageManagerImpl.setApplicationEnabledSetting(Ljava/lang/String;IIILjava/lang/String;)V`, PUBLIC | **CHANGED — owner class**. S3 stays unbuilt (build only on observed evidence, per DESIGN) |

## Verdicts — `framework.jar`

| # | Target | Found in this build | Verdict |
|---|---|---|---|
| 11 | `android.hardware.input.InputManager.injectInputEvent(InputEvent, int)` (root-helper injection path, DESIGN §4.1/§4.4) | `InputManager.injectInputEvent(Landroid/view/InputEvent;I)Z`, PUBLIC, hiddenapi UNSUPPORTED (greylist-class: callable from privileged/root contexts) | **CONFIRMED** |
| 12 | `InputManager.injectInputEvent(InputEvent, int, int)` | Present, PUBLIC, hiddenapi **BLOCKED** | Present but blocked for ordinary apps — the root helper uses the 2-arg form (#11); noted so nobody reaches for the 3-arg form |
| 13 | `android.provider.Settings.Secure.getString(ContentResolver, String)` (Layer-1 gate hook, DESIGN §3.1) | `Settings$Secure.getString(Landroid/content/ContentResolver;Ljava/lang/String;)Ljava/lang/String;`, PUBLIC STATIC, public SDK API | **CONFIRMED** — app-process hook target is stable public API |

## Consequences for the code in this repo

- **Layer 2 (this phase) hooks exactly three methods**, all CONFIRMED above:
  `ActivityManagerService.forceStopPackage(String, int)`,
  `ActivityManagerService.forceStopPackageLocked(String, int, String)`,
  `ActivityManagerService.killBackgroundProcesses(String, int)` (corrected signature).
  Installation is **atomic and fail-closed** (DESIGN §5.1 rule 5): all three are
  resolved reflectively first; if any is missing at runtime, **none** is installed.
- Everything marked CHANGED/MISSING above is **out of the hook plan** until a future
  phase re-verifies and a new design note amends this file.
- A crDroid OTA invalidates this document. The module's fail-closed installation
  turns an invalidated build into a logged no-op, never a crash (DESIGN §5.2 rule 9).
