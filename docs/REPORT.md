# MacroDroid — Phase 1 Reverse-Engineering Report

**Target:** MacroDroid – Device Automation, `com.arlosoft.macrodroid`
**Device context:** Poco F4 (munch), crDroid, Android 16, KernelSU root, Vector (LSPosed)
**Phase:** 1 of the "MacroDroid on Root + Vector only" project — analysis & design only. No code was written, nothing was run on a device.
**Date:** 2026-12-03

---

## Part A — Target acquisition & verification

| Item | Value (verified locally from the file itself) |
|---|---|
| Package | `com.arlosoft.macrodroid` |
| versionName | **6.2.9** |
| versionCode | **1502000009** |
| Release date | 2026-11-26 (Uptodown/AppBrain); Aptoide copy fetched 2026-12-02 |
| File | `apk/macrodroid-6.2.9.apk` — 97,757,733 bytes, single **universal APK** (not a split bundle; contains x86_64 + arm ABIs, 8 DEX files, 9,873 entries) |
| MD5 | `ce742bf88c6ff8033f1c1f7e6c1b22b7` — matches Aptoide's published MD5 exactly |
| SHA-256 | `1145b6056ba5ce8c3ffd4eb160f1692d302f4b0eab6c3aee70777d6b09091886` |
| Signer | CN=Jamie Higgins, O=Arlosoft, C=UK — SHA-1 `b8f69e9f8ee32e3a574fafade65bb43817771028` (genuine developer certificate, verified with apksigner) |
| minSdk / targetSdk / compileSdk | 24 / 36 / 37 |
| Source | Aptoide direct pool URL (APKMirror's newest upload at check time was 6.2.5, 2026-11-21; Uptodown lists 6.2.9 but serves it behind its own download flow — the Aptoide file is byte-identical in version and carries the genuine ArloSoft signature) |

**Version-gap statement:** 6.2.9 is the latest version published by every index checked (Uptodown, AppBrain, Aptoide, APKPure) as of 2026-12-03. No newer version exists in any channel we can access. **Gap: none.**

Tooling used: apktool 2.12.1 (full decode — smali for all 8 DEX files + resources, ~956 MB tree), aapt/aapt2 (build-tools 35.0.0), dex strings analysis. jadx 1.5.3 was run on the whole APK but the VM (6 GB RAM) OOM-killed it at ~57% (23,680 / 41,517 classes written to `decode/jadx/` before the kill); all findings below are therefore grounded in the **complete smali output**, which is authoritative. Where a method's purpose is inferred from its signature/call sites rather than read line-by-line, that is stated.

---

## Part B — Reverse-engineering map

### B1. Engine architecture

**Process model.** Everything runs in the single main process. The only `android:process` exception in the manifest is `com.arlosoft.macrodroid.ai.llm.litert.LocalLlmService` (`:llm`, on-device LLM feature). There is no separate engine process — if the main process dies, all automation dies with it. This is the single most important survival fact for Part C.

**Keep-alive / engine shell.** `com.arlosoft.macrodroid.MacroDroidService` (smali_classes3, 897 lines of smali) is a thin foreground service: `onCreate()` calls `startForeground(...)` (both the typed and untyped overloads appear), `onStartCommand()` (line 227) is the long pole that (re)initialises trigger machinery, `onTaskRemoved()` (line 703) handles swipe-away restarts. The service itself contains almost no business logic.

**Real engine pieces:**
- `com.arlosoft.macrodroid.app.MacroDroidApplication` (+ companion `MacroDroidApplication$a`) — app init, referenced by virtually every trigger/action as the macro registry/dispatcher hub.
- Macro invocation entry points are visible as static methods on the accessibility service itself (see B2) — `MacroDroidAccessibilityServiceJellyBean.l(Macro, TriggerContextInfo, Trigger, Z, I, Z, Stack, ResumeMacroInfo)`, `.o(Macro, String, List, Z)`, `.p(Macro, String, List, String, List, La8a;)` — i.e. event sources call shared "invoke macro" statics rather than a single central runner class.
- **Macro store:** `com.arlosoft.macrodroid.macro.c` (smali_classes3) is the persistence manager; it references the path suffix `/macros.json` — macros are serialised to **`macros.json` in the app's private files directory** (Gson-style JSON; `ExportMacrosAction` exports the same format, optionally encrypted with a password). A Room database named **`macroDroidDatabase`** (string in DEX) holds supporting data. SharedPreferences/DataStore hold settings (a `libdatastore_shared_counter.so` is bundled).
- **Catalog size (this build):** ~280 top-level classes under `com.arlosoft.macrodroid.action`, ~167 under `com.arlosoft.macrodroid.triggers`, plus constraints under `.constraint` — each feature is one class (+ an `info/` descriptor class), all extending common bases (`Action`/`Trigger`/`SelectableItem`). Adding/removing a privileged channel never requires touching the catalog classes themselves if the channel is abstracted below them — but MacroDroid's abstraction is only partial (see B2).

**Trigger delivery** is decentralised: each trigger family owns a BroadcastReceiver, a JobService, or a dedicated Service (60+ components in the manifest: `LocationTriggerService`, `IncomingSMSCheckerService`, `CallStateOffHookService`, `CheckCalendarService`, `DetectMusicService`, `GeofenceTransitionService`, …). There is no single trigger bus to hook; the shared seams are the macro-invocation statics and `MacroDroidApplication`.

**Existing privileged channels — MacroDroid already has THREE, not one:**

1. **Root (direct `su` exec).** Evidence:
   - `com.arlosoft.macrodroid.action.ShellScriptAction` (smali_classes3) contains the literal log strings `"Creating root shell"`, `"Creating non-root shell"`, `"Failed to create root shell (is the device rooted?): "` and executes `su` (line 4330) — the Shell Script action's root mode spawns a persistent root shell via `Runtime.exec("su")`.
   - `com.arlosoft.macrodroid.action.RebootAction` — `su` exec (line 774) for reboot/power actions.
   - `com.arlosoft.macrodroid.action.services.ReplayTouchesService` — `su` exec (line 230): recorded-touch replay is implemented over a root shell (sendevent/input path), i.e. **a root input-injection path already exists inside MacroDroid**.
   - Manifest declares `android.permission.ACCESS_SUPERUSER`; `com.arlosoft.macrodroid.constraint.IsRootedConstraint` exists (root-state constraint).
   - The Stericson **RootTools/RootShell** library is present in the DEX (`Lcom/stericson/RootTools/...`, `/su/bin/su`, `/system/bin/su` path tables in strings) but **no direct invoke sites from `com.arlosoft.*` classes were found** — current root execution is hand-rolled `su` exec; RootTools appears vestigial/transitive. (Absence-of-evidence caveat: reflection use can't be excluded from static analysis alone.)
   - Root today is therefore *per-action and opt-in*: Shell Script (root mode), Reboot/Power actions, Touch Replay, and root variants inside a few system-setting actions. There is **no global "root mode"** in the app.

2. **MacroDroid Helper app** (`com.arlosoft.macrodroid.helper`, a separate ADB-privileged companion APK). The main app talks to it over broadcasts with extras `com.arlosoft.macrodroid.helper.COMMAND / .RESULT / .LOG` and a log receiver `com.arlosoft.macrodroid.logging.helper.HelperLogMessageBroadcaseReceiver` (manifest). Callers found in: `SetWifiAction`, `SetBluetoothAction`, `SetHotspotAction`, `ShellScriptAction`, `CheckPixelColorAction`, `GetLightLevelAction`, `AllowLEDNotificationLightAction`, and more. The helper is how MacroDroid performs WRITE_SECURE_SETTINGS-class operations on unrooted devices.

3. **Shizuku.** Manifest declares `moe.shizuku.manager.permission.API_V23` — MacroDroid can use Shizuku as a third privileged channel.

### B2. The Accessibility surface — the critical map

MacroDroid declares **two** AccessibilityServices, plus two plain front-end services for UI queries:

| Component | Class | Manifest config |
|---|---|---|
| Main (triggers) service | `com.arlosoft.macrodroid.triggers.services.MacroDroidAccessibilityServiceJellyBean` | `res/xml/accessibilityservice.xml` |
| UI Interaction service | `com.arlosoft.macrodroid.action.services.UIInteractionAccessibilityService` | `res/xml/uiinteractionaccessibilityservice.xml` |
| Screen-content front-end | `com.arlosoft.macrodroid.triggers.services.QueryUiService` (exported=false) | plain Service |
| Screenshot front-end | `com.arlosoft.macrodroid.triggers.services.QueryUiScreenshotService` (exported=false) | plain Service |

**Main service config** (`accessibilityservice.xml`, verbatim capabilities):
`eventTypes = typeWindowStateChanged | typeNotificationStateChanged | typeWindowsChanged`, `flags = flagReportViewIds | flagRequestFilterKeyEvents | flagRetrieveInteractiveWindows`, `canRetrieveWindowContent=true`, `canRequestFilterKeyEvents=true`, `canRequestFingerprintGestures=true`, `canTakeScreenshot=true`, notificationTimeout 200 ms.

**UI Interaction service config** (`uiinteractionaccessibilityservice.xml`):
`eventTypes = typeViewClicked | typeViewLongClicked | typeViewFocused | typeWindowStateChanged`, `flags = flagIncludeNotImportantViews | flagReportViewIds | flagRetrieveInteractiveWindows`, `canRetrieveWindowContent=true`, `canPerformGestures=true`, `canRequestTouchExplorationMode=true`, `canRequestFilterKeyEvents=true`, `canTakeScreenshot=true`.

#### B2.1 Main service internals (`MacroDroidAccessibilityServiceJellyBean`, smali_classes4, 14,292 lines)

- **Singleton access:** `public static volatile E` holds the live instance; the whole app reaches the service through this field and through the companion object `A` (`$a`). Direct readers of `E` outside the service: `triggers/KeyboardOpenCloseTrigger` and `java/AccessibilityServiceAccessImpl` — a remarkably small seam (see B2.4).
- **`onAccessibilityEvent(AccessibilityEvent)`** (line 7996) dispatch, verified from smali:
  - `TYPE_WINDOWS_CHANGED` (0x400000): calls `d()` and, on API ≥ 28, inspects `getWindowChanges()` (bits 0x60) and forwards a window-info object (`Lb8a;`) to `h(Lb8a;)` — window/focus change tracking.
  - `TYPE_WINDOW_STATE_CHANGED` (0x20): reads `getPackageName()` — foreground-app tracking → **Application Launched / Application Closed triggers** and current-app magic text.
  - `TYPE_NOTIFICATION_STATE_CHANGED` (0x40 branch present at method offset +593) — notification events also arrive here (a parallel path to the NotificationListener; used for the Notification trigger when the listener route isn't the active one and for notification-content magic text).
  - References `triggers/AssistantActivatedTrigger` (13×) — the **Assistant Activated trigger** is dispatched from this service.
- **`onKeyEvent(KeyEvent)`** (line 8994) → dispatches `triggers/VolumeButtonTrigger` (the `flagRequestFilterKeyEvents` capability exists for this).
- **`onServiceConnected()`** (line 10285) registers a `FingerprintGestureController.FingerprintGestureCallback` (line ~10436) → **Fingerprint Gesture trigger**.
- **Screenshot pipeline:** methods `j(Bitmap, String, Z, Z, I, I, I, I, Z, D, Z, I, J)La8a;` and `k(Lb8a; Lph3;)` implement screenshot capture + region/OCR-style processing on top of `AccessibilityService.takeScreenshot` — this backs screenshot-content features and `ReadScreenshotContentsAction`-family functionality.
- Also holds: a `ScreenOffReceiver`, a `Timer`, an overlay `View` (static `F`) via `WindowManager` (static volatile `D`) — the service also manages an accessibility overlay window.

#### B2.2 UI Interaction service internals (`UIInteractionAccessibilityService`, smali_classes3, 24,344 lines)

- **Singleton access:** `public static volatile G` = live instance; companion object `E` (`$a`); state held in obfuscated flow fields (`I`–`M`, type `La4d;`).
- **Node-tree engine (static helpers operating on `AccessibilityNodeInfo`):** `A(NodeInfo, I, I, I)`, `B(NodeInfo, String, Z, I)→Point`, `C(NodeInfo, I)→NodeInfo`, `D(NodeInfo, ArrayList, I)`, `E(I, NodeInfo, ArrayList, Z)`, `H(NodeInfo)→I`, `K(NodeInfo)→String`, `L(NodeInfo, Set, I)→String`, `U(NodeInfo, Bundle)→Z`, `X(I, NodeInfo, String)→Z`, `c0(NodeInfo, Bundle)→Z` — find-node-by-text/view-id/coordinates, extract-all-text, and perform-node-action helpers. **All** UI reading and acting funnels through these statics + `getRootInActiveWindow()` / `getWindows()`.
- **Consumers (classes referencing the service):** `action/UIInteractionAction`, `action/TakeScreenshotAction`, `action/ReadScreenshotContentsAction`, `action/InputKeyEventAction`, `action/WhatsAppAction`, `action/SetHotspotAction`, `action/receivers/UiInteractionNotificationPressReceiver`, `action/p` (obfuscated action helper).
- **UI Interaction operation vocabulary** (`action/UiInteractionConfiguration$*`, verified class list): `Click`, `Copy`, `Cut`, `Paste`, `ClearSelection`, `Gesture`, `GestureEntry`, `GestureSequence`, `PinchZoom`, `TwoFingerRotate`, `PressBack`, `PressEnter` — plus the option enum in `UIInteractionAction$UIInteractionOption` (click/long-click by coordinates, by text, by view ID; scroll; set text; etc.).

#### B2.3 Everything that depends on Accessibility — dependency inventory

**Triggers:**
| Trigger | Path |
|---|---|
| Application Launched / Closed | Main service, `TYPE_WINDOW_STATE_CHANGED` package tracking (usage-stats/`RunningApplicationServiceV22` is the non-a11y fallback) |
| Screen Content | `triggers/ScreenContentTrigger` → `QueryUiService` → main/UI service node tree |
| Keyboard Opened / Closed | `triggers/KeyboardOpenCloseTrigger` reads main-service singleton `E` directly |
| Volume Button (long-press etc.) | Main service `onKeyEvent` (key filtering) |
| Fingerprint Gesture | Main service `FingerprintGestureController` callback |
| Assistant Activated | Dispatched inside main service `onAccessibilityEvent` |
| Notification (content variants) | Main service `TYPE_NOTIFICATION_STATE_CHANGED` branch (parallel to NotificationListener path) |
| Accessibility Service State | `triggers/AccessibilityServiceStateTrigger` — meta-trigger *about* accessibility itself |
| UI Interaction-adjacent waits ("Wait until screen content…") | Screen Content machinery above |

**Actions:**
| Action | Path |
|---|---|
| UI Interaction (all ops in B2.2) | UI Interaction service, exclusively |
| Take Screenshot | UI Interaction service (`takeScreenshot`) |
| Read Screenshot Contents | UI Interaction service / main service screenshot pipeline (`j(...)`/`k(...)`) |
| Input Key Event | References UI Interaction service |
| WhatsApp (send via UI automation) | References UI Interaction service |
| Accessibility Service (enable/disable a service) | `action/AccessibilityServiceAction` — meta-action about accessibility itself |
| Check Image on Screen / Check Pixel Color | Screenshot-based; these reference the **Helper** channel (and screenshot sources) rather than the a11y singleton — mixed dependency |

**Constraints:** `constraint/AccessibilityServiceStateConstraint` — gates macros on an accessibility service being on/off.

**Scripting facade:** `com.arlosoft.macrodroid.java.AccessibilityServiceAccess` is an interface mirroring the *entire* `AccessibilityService` API (`getRootInActiveWindow()`, `getWindows()`, `performGlobalAction(I)`, `dispatchGesture(...)`, `takeScreenshot(...)`, `findFocus(I)`, `isAvailable()`, …); `AccessibilityServiceAccessImpl` (1,321 lines) wraps **both** services and exposes them to MacroDroid's BeanShell/Java code feature (the APK bundles BeanShell assets under `bsh/`). Any replacement bridge must keep this facade working or Java-code macros break.

#### B2.4 How the app knows accessibility is "on" — the gating map

There is **no** central `AccessibilityManager.getEnabledAccessibilityServiceList()` call anywhere in `com.arlosoft.*` (searched all DEXes — zero call sites). The app instead uses:

1. **Singleton liveness (the de-facto gate):** features check `MacroDroidAccessibilityServiceJellyBean.E != null` / `UIInteractionAccessibilityService.G != null`. If the service isn't bound by the system, the instance is null and the feature silently no-ops or shows its "enable accessibility" prompt. This is the check that matters most — and it is a *field read*, not a settings read.
2. **Direct Secure-settings reads (2 classes only):** `constraint/AccessibilityServiceStateConstraint` and `action/SetDigitalAssistantAction` read `Settings.Secure` `"enabled_accessibility_services"`.
3. **Nag/repair UX:** `com.arlosoft.macrodroid.accessibility.KeepAccessibilityServicesRunningActivity` (a dedicated activity whose whole job is coaxing the user to re-enable the services — direct evidence of the real-world problem Ahmed describes: the services get switched off / killed by OEM battery managers and the app can only nag), and `utils/AccessibilityInfoActivity` (diagnostics screen listing service states).
4. **Selection-time gating:** trigger/action picker UI marks items that need accessibility and routes to the system accessibility settings when the singleton is null (behaviour implemented across the `info/` descriptor classes and selection activities; the hard runtime gate remains #1).

#### B2.5 Share of the catalog affected

By class count, direct accessibility dependence is small — roughly **8–10 of ~167 trigger classes, 6–8 of ~280 action classes, 1 constraint**, plus the scripting facade. **≈5% of the feature catalog.** But it is the highest-value 5%: *all* UI automation (click/swipe/type on other apps), all screen-content reading, screenshots, and the foreground-app trigger in its low-latency form. The other ~95% (time, battery, sensors, connectivity, telephony, files, shell, HTTP, etc.) never touches accessibility.

### B3. Full permission / special-access inventory

The manifest declares **121 `uses-permission` entries** (`notes/permissions.txt`). They fall into four groups:

**Group 1 — Dangerous/runtime permissions that map to real features** (each is needed by specific triggers/actions; none can be "removed" without losing that feature, but on a rooted device they can be *granted silently* via `pm grant` / appops instead of user prompts):
`CAMERA`, `RECORD_AUDIO`, `ACCESS_FINE/COARSE/BACKGROUND_LOCATION`, `READ/RECEIVE/SEND_SMS`, `READ_CONTACTS`, `READ/WRITE_CALL_LOG`, `CALL_PHONE`, `ANSWER_PHONE_CALLS`, `PROCESS_OUTGOING_CALLS`, `READ_PHONE_STATE/NUMBERS`, `READ/WRITE_CALENDAR`, `ACTIVITY_RECOGNITION`, `BODY_SENSORS`, `BLUETOOTH_*`, `NFC`, `READ_MEDIA_AUDIO`, `POST_NOTIFICATIONS`, `QUERY_ALL_PACKAGES`, `MANAGE_EXTERNAL_STORAGE`/`WRITE_EXTERNAL_STORAGE`.

**Group 2 — Special accesses (the "annoying" ones Ahmed wants gone):**
| Access | Manifest / component evidence | What actually needs it | Root/hook replacement |
|---|---|---|---|
| Accessibility (×2 services) | B2 | UI automation + screen content + several triggers | **This project** (DESIGN.md) |
| Notification Listener | `triggers/services/NotificationService`, `NotificationServiceOreo` (`BIND_NOTIFICATION_LISTENER_SERVICE`) | Notification trigger/action (read & interact with notifications) | Keep the listener *component* but grant it via root (`cmd notification allow_listener`) — no user trip to settings; or feed notifications from the main a11y event path / a system_server NotificationManagerService hook later |
| Device Admin | `triggers/receivers/MacroDroidDeviceAdminReceiver` (`BIND_DEVICE_ADMIN`) | Screen-off/lock action (legacy path) | Root: `input keyevent 26` / `cmd power` — device admin is fully replaceable and should be retired |
| Draw over other apps | `SYSTEM_ALERT_WINDOW` | Floating buttons/text, drawer, scenes, block-touches, dim overlays (20+ overlay services in manifest) | Grant via `appops set SYSTEM_ALERT_WINDOW allow` / Settings write via root; the overlay mechanism itself stays |
| Usage stats | `PACKAGE_USAGE_STATS` | Foreground-app detection fallback (`RunningApplicationServiceV22`), app-usage triggers | Root grant (`appops set GET_USAGE_STATS allow`); or ATMS hook events (DESIGN Layer 2) |
| Exact alarm | `SCHEDULE_EXACT_ALARM` | Time triggers at exact times | Root grant / `cmd alarm` — grantable silently |
| Battery-optimisation exemption | `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | Engine survival on stock ROMs | Root: `cmd deviceidle whitelist +com.arlosoft.macrodroid` — and on Ahmed's device the KernelSU watchdog supersedes it (DESIGN) |
| Modify system settings | `WRITE_SETTINGS` | Brightness/volume-mode etc. actions | Root grant (appops `WRITE_SETTINGS allow`) |
| Install/delete packages | `REQUEST_DELETE_PACKAGES` (+ helper/root paths) | App management actions | Root `pm` commands |

**Group 3 — Signature/privileged permissions declared but inert for a normal install** (they only "light up" if the app is system-installed or the operation is proxied via helper/root — declaring them costs nothing and they are *not* user-facing prompts): `DUMP`, `MODIFY_PHONE_STATE`, `FORCE_STOP_PACKAGES`, `WRITE_SECURE_SETTINGS`, `WRITE_GLOBAL_SETTINGS`, `STATUS_BAR_SERVICE`, `EXPAND_STATUS_BAR`, `BLUETOOTH_PRIVILEGED`, `UPDATE_DEVICE_STATS`, `READ_LOGS`, `SET_VOLUME_KEY_LONG_PRESS_LISTENER`, `KILL_BACKGROUND_PROCESSES`, `REORDER_TASKS`, `GET_TASKS`, `ACCESS_SUPERUSER` (informational), `QUERY_ADVANCED_PROTECTION_MODE`, plus a long tail of OEM-specific permissions (Samsung/Huawei/Oppo/Honor face/iris/fingerprint, WireGuard/Amnezia tunnel control, Termux `RUN_COMMAND`, Samsung Routines read). **Design consequence:** the manifest is already written as if the app expects to be given privileged channels — our root/Vector design aligns with the app's own assumptions instead of fighting them.

**Group 4 — Ads/analytics-related:** `com.google.android.gms.permission.AD_ID`, `ACCESS_ADSERVICES_AD_ID/ATTRIBUTION` (free-tier ads; Meta Audience Network DEX sits in `assets/audience_network/`).

### B4. Integrity & licensing (brief — not a Pro-unlock project)

- **Pro/upgrade:** Play Billing Library is integrated (`com.android.billingclient.*`; app-side caller `com.arlosoft.macrodroid.upgrade.billing.g`), with `upgrade/UpgradeActivity3`, `upgrade/UpgradeSupportActivity2`, and a server component: `upgrade/model/UpgradeResponse` + `action/email/api/UpgradeApi` — upgrade state is at least partly server-validated. Classification: **mixed client/server; do not touch.**
- **Play Licensing (LVL):** manifest declares `com.android.vending.CHECK_LICENSE`; the APK contains only the LVL **AIDL stubs** (`com/android/vending/licensing/ILicensingService`, `ILicenseResultListener`) and **no `LicenseChecker` usage was found in app code** — LVL appears vestigial next to Billing.
- **Self-integrity:** **No self-signature verification was found in `com.arlosoft.*`** — zero reads of `PackageInfo.signatures`, zero `GET_SIGNATURES`/`signingInfo` call sites in app packages (searched all DEXes). Nothing in the app itself appears designed to detect re-signing. Caveats: (a) static absence-of-evidence is not proof — a check could hide in an obfuscated library class outside `com.arlosoft.*`; (b) `libCrashGuard.so` (native, with `crashguard.db`) is bundled — its vendor purpose is crash reporting, but any native component is a potential tamper tripwire and must be treated as *unverified* until runtime-tested; (c) Play-side protections (Play Integrity via Firebase App Check strings are present in the app ecosystem) can still refuse service to a modified build for cloud features (template store, remote control) regardless of local checks.
- **Practical consequence for this project:** our design does **not** re-sign or modify the MacroDroid APK at all — LSPosed hooks the *stock, Play-signed* app in memory. The entire integrity question is therefore mostly moot, which is a deliberate architectural advantage (see DESIGN.md §1).

### B5. Obfuscation & patchability assessment

- **R8-obfuscated, moderately:** feature classes keep their real names (`com.arlosoft.macrodroid.action.UIInteractionAction` etc. — kept, most likely for Gson macro serialisation, which stores class names in `macros.json`), but **member names are obfuscated** (fields `c`, `d`, `E`, `G`; methods `a()`…`p()`) and many internal/data classes are fully renamed to root-package short names (`Lb8a;`, `Lph3;`, `La4d;`).
- **Strings are in cleartext** (log messages, `su` paths, settings keys all readable). No string encryption, no DEX packing/encryption, no commercial protector detected. Native code is limited to standard libraries (QuickJS `libquickjs.so` for the JS engine, ML Kit translate, Glide/Fresco, CrashGuard).
- **Patchability verdict: HIGH for analysis, and — more importantly — the app is unusually *hook-friendly*:** its accessibility consumption is concentrated behind (1) two static singleton fields, (2) two companion objects, (3) one static node-tree helper set, and (4) one scripting facade interface. Those are exactly the seams an LSPosed module wants. The risk in this project is not MacroDroid — it is `system_server` (Part C / DESIGN.md).

---

## Appendix — evidence index (all under `~/workspace/MacroDroidRoot/`)

- `apk/macrodroid-6.2.9.apk` — verified target (hashes in Part A)
- `notes/permissions.txt` — full 121-permission dump (aapt)
- `notes/manifest-xmltree.txt` — full manifest tree (4,487 lines)
- `decode/apktool/` — complete apktool decode (smali + resources); key files:
  - `res/xml/accessibilityservice.xml`, `res/xml/uiinteractionaccessibilityservice.xml`
  - `smali_classes4/com/arlosoft/macrodroid/triggers/services/MacroDroidAccessibilityServiceJellyBean.smali`
  - `smali_classes3/com/arlosoft/macrodroid/action/services/UIInteractionAccessibilityService.smali`
  - `smali_classes3/com/arlosoft/macrodroid/java/AccessibilityServiceAccess.smali` / `AccessibilityServiceAccessImpl.smali`
  - `smali_classes3/com/arlosoft/macrodroid/action/ShellScriptAction.smali`, `MacroDroidService.smali`, `macro/c.smali`
- `decode/jadx/` — partial jadx output (OOM-killed at ~57%; use smali as authority)
- `decode/dex/all-strings.txt` — 353,688 strings across all 8 DEX files
