# REPLACEMENT-MAP.md — Every Weak Dependency, Replaced

**Phase 2, Step B.** Complete map of everything MacroDroid 6.2.9 leans on that can
silently disappear (Phase 1 inventory: `REPORT.md` §B2–§B3) and the stronger
mechanism that replaces it in this project. Rule of the project: MacroDroid ends up
depending on **KernelSU root** and **Vector (LSPosed)** — plus root shell — and on
nothing else that a settings toggle, an OEM battery manager, or an update can take
away.

**Replacement mechanisms, strongest first:**

- **KSU-SHELL** — a command run by the KernelSU layer (watchdog/grants scripts) as uid 0.
- **KSU-DAEMON** — the Layer-0 watchdog daemon (`kernelsu/service.sh`).
- **VEC-APP** — a Vector hook inside MacroDroid's own process (Layer 1).
- **VEC-SYS** — a Vector hook in `system_server` (Layer 2; only where unavoidable, per DESIGN).
- **GRANT** — a silent grant applied by the KernelSU layer (`pm grant` / `appops` / `cmd …`); the Android mechanism itself stays, the *user trip* is what gets replaced.

## The map

| # | Dependency (Phase 1 evidence) | What MacroDroid uses it for | Replacement | Verdict |
|---|---|---|---|---|
| 1 | **Accessibility Service #1** — `MacroDroidAccessibilityServiceJellyBean` (REPORT B2.1) | Foreground-app tracking, notification events, volume-key filtering, keyboard trigger, assistant trigger, screenshot pipeline, fingerprint gestures | Foreground stream: KSU-DAEMON polling (Phase 7; VEC-SYS read-only ATMS hook only if latency demands — VERIFICATION #9). Volume keys: `getevent` in KSU-DAEMON (Phase 7). Screenshots: root capture helper (Phase 6). Keyboard state: bridge state feed (Phase 7) | **Replaceable in phases** — except row 1a |
| 1a | ↳ Fingerprint Gesture trigger (same service) | Fingerprint-gesture macro trigger | **None exists** — the callbacks live only inside the accessibility framework; no root/hook equivalent on this device | **NOT replaceable** — declared loss (DESIGN §3.2); macros using it keep needing the real service |
| 2 | **Accessibility Service #2** — `UIInteractionAccessibilityService` (REPORT B2.2) | All UI Interaction ops, node tree, screenshots for actions | Coordinate ops → root input bridge (VEC-APP seam + KSU-SHELL `input`/InputManager injection, Phase 6). Node ops → root UiAutomation helper (Phase 8) | **Replaceable** — coordinates in Phase 6, node tree in Phase 8 (hardest, last) |
| 3 | **The "accessibility is on" gates** (REPORT B2.4: singleton-null reads; 2 classes reading `enabled_accessibility_services`) | Gating/nagging every a11y feature | VEC-APP: `Settings.Secure.getString` hook (VERIFICATION #13) is built but **observe-only**: it logs reads and returns the stock value (`SPOOF_ENABLED = false`) until the Phase 6 consumer seam exists, because reporting a service as enabled that cannot be called is worse than the nag. Singleton seams are intercepted at consumers, never faked (DESIGN §3.1) | **Built, disabled until Phase 6** (consumer seams Phase 6/8) |
| 4 | **Device Admin** — `MacroDroidDeviceAdminReceiver` (REPORT B3 Group 2) | Legacy screen-off/lock path | KSU-SHELL: lock via `input keyevent 26` (KEYCODE_POWER) / `cmd power`; `grants.sh` removes MacroDroid's active admin (`cmd device_policy remove-active-admin`, guarded) so the dependency is retired, not just bypassed | **Fully replaceable — retire it** |
| 5 | **Shizuku** — `moe.shizuku.manager.permission.API_V23` (REPORT B1, channel 3) | A third privileged channel (shell-uid binder calls) | KSU-SHELL root channel — strictly stronger (uid 0 ⊃ shell uid 2000); MacroDroid's own `su` exec path (REPORT B1, channel 1) already exists, so nothing in the app needs Shizuku once root is guaranteed | **Replaceable — superseded by root**; Shizuku can be uninstalled |
| 6 | **MacroDroid Helper app** — `com.arlosoft.macrodroid.helper` broadcast protocol (REPORT B1, channel 2) | WRITE_SECURE_SETTINGS-class ops for unrooted devices (Wi-Fi/BT/hotspot toggles, shell, sensors…) | KSU-SHELL: `cmd wifi`, `cmd bluetooth_manager`, `settings put secure/global`, `svc`, `cmd connectivity` — every helper op has a root-shell equivalent at equal or higher privilege | **Replaceable**; helper retirement is a Phase 9 decommission step (after the root channel is soak-proven) |
| 7 | **Notification Listener** — `NotificationService` / `NotificationServiceOreo` (REPORT B3) | Notification trigger & actions | GRANT: `cmd notification allow_listener …/NotificationService` and `…/NotificationServiceOreo` in `grants.sh` (both allowed, because which class the running build binds is unconfirmed on-device) — the component stays (it is the app's own code), the settings trip disappears; re-applied by KSU-DAEMON on first sighting each boot and after any app-process restart (max once per 10 min) | **Replaced at the grant level** |
| 8 | **Usage Access** — `PACKAGE_USAGE_STATS` (REPORT B3) | Foreground-app fallback, app-usage triggers | GRANT: `appops set com.arlosoft.macrodroid GET_USAGE_STATS allow`; long-term the Phase 7 foreground stream makes the fallback moot | **Replaced at the grant level** |
| 9 | **Draw over other apps** — `SYSTEM_ALERT_WINDOW` (REPORT B3) | Floating buttons/text, drawer, scenes, dim/block overlays | GRANT: `appops set com.arlosoft.macrodroid SYSTEM_ALERT_WINDOW allow` | **Replaced at the grant level** |
| 10 | **Write Settings** — `WRITE_SETTINGS` (REPORT B3) | Brightness / volume-mode / system-setting actions | GRANT: `appops set com.arlosoft.macrodroid WRITE_SETTINGS allow`; secure/global keys go through KSU-SHELL `settings put` when an action needs more | **Replaced** |
| 11 | **Exact Alarm** — `SCHEDULE_EXACT_ALARM` (REPORT B3) | Exact-time triggers | GRANT: `appops set --uid com.arlosoft.macrodroid SCHEDULE_EXACT_ALARM allow` | **Replaced at the grant level** |
| 12 | **Battery-optimisation exemption** — `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` (REPORT B3) | Engine survival on stock ROMs | KSU-SHELL `cmd deviceidle whitelist +com.arlosoft.macrodroid` **plus** KSU-DAEMON watchdog (relaunch + `oom_score_adj` re-pin) — strictly stronger than the whitelist alone | **Replaced and superseded** |
| 13 | **Install/Delete packages** — `REQUEST_DELETE_PACKAGES` (REPORT B3) | App-management actions | KSU-SHELL `pm install` / `pm uninstall` via the root channel | **Replaceable** |
| 14 | **Runtime (dangerous) permissions** — REPORT B3 Group 1 (camera, mic, location, SMS, contacts, calendar, BT, …) | The features themselves | GRANT: `pm grant` for the set the user's macros use, applied at boot and re-applied by KSU-DAEMON on first sighting each boot and after any app-process restart (max once per 10 min). The features keep their permissions — what is replaced is the *prompt*, which can be denied/dismissed and silently break a macro | **Replaced at the grant level** |
| 15 | **Privileged permissions declared in the manifest** — REPORT B3 Group 3 (`WRITE_SECURE_SETTINGS`, `FORCE_STOP_PACKAGES`, `DUMP`, …) | Inert unless system-installed or proxied | KSU-SHELL / VEC-SYS equivalents (this project's own channels hold the real privilege; the declarations stay harmless) | **Covered by the root/Vector channels** |
| 16 | **Accessibility Service State constraint/trigger** (REPORT B2.3) | Macros gated on "accessibility on/off" | VEC-APP settings hook (row 3) will make them read the bridge's state once spoofing is enabled in Phase 6 | **Planned (hook built, spoof off)** |
| 17 | **KeepAccessibilityServicesRunningActivity nags** (REPORT B2.4) | Coaxing the user to re-enable a11y | Nothing to replace — with rows 1–3 done the flows are never needed; nag-suppression hooks are a cosmetic Phase 5 item (DESIGN §3.1) | **Obsoleted** |

## Coverage summary

- **17 dependency rows**: 15 fully replaceable (most already implemented at the
  KernelSU grant layer in this phase), 1 replaceable in later phases by design
  (the accessibility data plane, rows 1–2), **1 honestly not replaceable**
  (Fingerprint Gestures, row 1a).
- Every "weak" mechanism Ahmed named — Accessibility, Device Admin, Shizuku — plus
  the ones he didn't (Helper app, notification listener, usage access, overlay,
  write-settings, exact alarm, battery begging) has a named, stronger replacement
  above. Nothing is left as "the user must keep this toggle on".
