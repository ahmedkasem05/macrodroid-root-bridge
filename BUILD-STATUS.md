# BUILD-STATUS.md — Phase 2 validation record

What was actually validated locally in the authoring VM (2026-12-03), and what
was not. The local VM cannot run Gradle (the sandbox resets localhost TCP
between processes, which breaks the Gradle daemon), so the full Android build
is delegated to GitHub Actions (`.github/workflows/build.yml`). Everything
that *can* be proven without Gradle is proven below.

## Framework verification (docs/VERIFICATION.md)

- ✅ `services.jar` / `framework.jar` from Ahmed's phone: zip structure sane,
  dex files extracted (3 + 6), class/method inventory read with `dexdump`.
- ✅ All DESIGN.md system_server targets checked; verdicts: 3 CONFIRMED for
  the S1 veto family (one with a dex-corrected signature), freezer family
  CONFIRMED (deferred), input-injection fallback CHANGED (renamed
  `injectInputEventToTarget`), ATMS foreground target CHANGED (renamed
  `setLastResumedActivityUncheckLocked`), PMS S3 target CHANGED (owner class
  is `PackageManagerService$IPackageManagerImpl`). Changed/missing targets
  are out of the hook plan, per the fail-closed rule.
- ✅ framework.jar: `InputManager.injectInputEvent(InputEvent, int)`
  CONFIRMED; `Settings.Secure.getString(ContentResolver, String)` CONFIRMED.

## Kotlin module (module/)

- ✅ **Compile check passed**: all five sources (`Safety.kt`,
  `MdBridgeModule.kt`, `SystemServerShield.kt`, `RootInputBridge.kt`,
  `MacroDroidHooks.kt`) compiled with `kotlinc` against the Xposed API 82
  stub jar. `MacroDroidHooks.kt` additionally needs `android.*` classes; the
  local check compiled it against minimal hand-written stubs of
  `android.content.ContentResolver` and `android.provider.Settings$Secure`
  with the exact signatures used (the sandbox's API-35 `android.jar` crashes
  this kotlinc's FIR resolver — a tooling quirk, recorded here so nobody
  mistakes it for a code problem). The real SDK compile happens in CI.
- ✅ The compile check caught one real bug before it shipped:
  `XposedHelpers.hookMethod` does not exist — corrected to
  `XposedBridge.hookMethod` in `SystemServerShield.kt`.
- ✅ **JVM unit test passed**: `module/local-test/InputCommandsTest.kt`,
  8/8 checks — exact command strings for tap/swipe/keyevent, boundary
  values accepted, out-of-range values rejected (the shell-injection
  contract of the root input bridge).
- ✅ Every hook in the shipped code was re-read against VERIFICATION.md:
  Layer 2 hooks exactly targets #1, #2, #3 and nothing else; installation
  is atomic (all three resolved first) and fail-closed.
- ⚠️ **Not validated locally**: the Gradle/Android build itself (APK
  packaging, manifest merge, dexing) — CI's job. Runtime behaviour on the
  device — Phase 3's job (staged install + soak, DESIGN.md §5.5).

## CI (GitHub Actions)

- ✅ Run #30 on `main` at commit `948c9a65` finished green: JDK 17, SDK 36,
  shell syntax check, debug and release Gradle builds, artifact
  `macrodroid-root-bridge` (769118 bytes, not expired). No `KEYSTORE_*`
  secrets are configured, so the signing step is skipped and the APK in the
  artifact is the debug-signed one (it installs directly). The release step
  runs on tags only. The shell syntax check is `sh -n` on the CI runner, not
  on the phone's toybox shell.
- ⚠️ CI proves it compiles and packages. It does not prove runtime behaviour.

## KernelSU module (kernelsu/)

- ✅ `sh -n` syntax check passed for `service.sh`, `grants.sh`,
  `post-fs-data.sh`, `uninstall.sh` (CI repeats this check on every push).
- ✅ Manual review: every external command is guarded (`|| true` /
  outcome-logging wrapper), the watchdog has single-instance locking,
  exponential backoff (15s → 30s → 60s cap) and a bounded log, the
  kill-switch flag parks the daemon, and `service.sh` returns immediately
  (daemon detached) so boot can never hang on it.
- ⚠️ **Not validated locally**: actual execution on the device (Phase 3).
- ✅ Second review pass (2026-12-03): the watchdog was run in a sandbox with
  stubbed `pidof`/`am`/`pm`: arming on a fresh app heartbeat, one poke after
  three stale checks, disarm until a fresh beat, the grants pass and the
  daily backup all behaved as designed.

## GitHub publish

- Status recorded in the Phase 2 report to Ahmed (repo URL if read-back
  verified, otherwise the exact approval/selection blocker). The local tree
  is complete and git-initialized either way, so a blocked publish loses
  nothing.
