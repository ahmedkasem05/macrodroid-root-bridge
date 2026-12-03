#!/system/bin/sh
# grants.sh - silently apply every grant MacroDroid would otherwise beg the user for.
#
# Part of the MacroDroid Root Bridge (Layer 0, KernelSU).
# Replaces, at the grant level: notification-listener toggle, usage access,
# overlay permission, write-settings, exact alarm, battery-optimisation exemption,
# device admin (retired), and the runtime permission prompts.
# See docs/REPLACEMENT-MAP.md rows 4, 7-12, 14.
#
# Defensive by contract: this script runs at boot and after package updates.
# It must NEVER fail the caller, never hang, and never exit non-zero.
# Every command is individually guarded; failures are logged, not propagated.

PKG="com.arlosoft.macrodroid"
STATE_DIR="/data/local/tmp/mdbridge"
LOG="$STATE_DIR/grants.log"

mkdir -p "$STATE_DIR" 2>/dev/null

log() {
    echo "$(date '+%Y-%m-%d %H:%M:%S') grants: $*" >> "$LOG" 2>/dev/null
    # Bounded like watchdog.log: this script runs on every boot and every
    # first MacroDroid sighting and writes ~30 lines per pass.
    if [ -f "$LOG" ]; then
        size=$(wc -c < "$LOG" 2>/dev/null || echo 0)
        if [ "$size" -gt 204800 ] 2>/dev/null; then
            tail -c 102400 "$LOG" > "$LOG.tmp" 2>/dev/null && mv "$LOG.tmp" "$LOG" 2>/dev/null
        fi
    fi
}

# run <description> <command...> - execute, log outcome, always succeed.
run() {
    desc="$1"; shift
    if "$@" >/dev/null 2>&1; then
        log "ok: $desc"
    else
        log "FAILED (ignored): $desc"
    fi
    return 0
}

# Do nothing if MacroDroid is not installed (e.g. first boot before restore).
if ! pm path "$PKG" >/dev/null 2>&1; then
    log "MacroDroid not installed; nothing to grant"
    exit 0
fi

# --- Special accesses (REPLACEMENT-MAP rows 7-11) ---------------------------

# Notification listener: keep the app's own component, remove the settings trip.
run "allow notification listener" \
    cmd notification allow_listener \
    "$PKG/com.arlosoft.macrodroid.triggers.services.NotificationService"
# The app declares a second listener class for Android 8+ (REPORT B3,
# VERIFICATION). Which one the running build binds is not confirmed on-device,
# so allow both: allowing a component that is not the active one is harmless.
run "allow notification listener (Oreo)" \
    cmd notification allow_listener \
    "$PKG/com.arlosoft.macrodroid.triggers.services.NotificationServiceOreo"

# Usage stats (foreground-app fallback / app-usage triggers).
run "appops GET_USAGE_STATS allow" appops set "$PKG" GET_USAGE_STATS allow

# Draw over other apps (floating buttons, scenes, overlays).
run "appops SYSTEM_ALERT_WINDOW allow" appops set "$PKG" SYSTEM_ALERT_WINDOW allow

# Modify system settings (brightness / volume-mode actions).
run "appops WRITE_SETTINGS allow" appops set "$PKG" WRITE_SETTINGS allow

# Exact alarms (exact-time triggers).
run "appops SCHEDULE_EXACT_ALARM allow" \
    appops set --uid "$PKG" SCHEDULE_EXACT_ALARM allow

# Battery: deviceidle whitelist (the watchdog in service.sh supersedes this,
# but the whitelist also keeps the app out of the cached bucket day-to-day).
run "deviceidle whitelist add" cmd deviceidle whitelist "+$PKG"

# --- Device admin: retire it (REPLACEMENT-MAP row 4) -------------------------
# Lock-screen duties move to root shell (input keyevent 26). If MacroDroid is
# still an active admin, remove it so the dependency is gone, not just bypassed.
# The guard must match ONLY an Enabled Device Admins entry: the dump prints
# components at line start as "<pkg>/<class minus package prefix>:" (the
# class part may or may not start with a dot), while the bare package name
# also appears in unrelated lists (e.g. "Packages subject to suspension"),
# which made the old grep -q "$PKG" guard attempt - and log as FAILED - a
# removal on every pass even with no admin present (verified on-device
# 2026-12-03: MacroDroid is not an enabled device admin at all).
ADMIN="$PKG/com.arlosoft.macrodroid.triggers.receivers.MacroDroidDeviceAdminReceiver"
if dumpsys device_policy 2>/dev/null | grep -Eq "^ +$PKG/[A-Za-z0-9_.]*MacroDroidDeviceAdminReceiver:"; then
    run "remove active device admin" cmd device_policy remove-active-admin "$ADMIN"
fi

# --- Runtime permissions (REPLACEMENT-MAP row 14) ---------------------------
# Granted silently so a dismissed prompt can never silently break a macro.
# The list mirrors the dangerous permissions MacroDroid's features use
# (REPORT.md B3 Group 1). Granting a permission the build does not declare
# fails harmlessly and is logged.
PERMS="
android.permission.CAMERA
android.permission.RECORD_AUDIO
android.permission.ACCESS_FINE_LOCATION
android.permission.ACCESS_COARSE_LOCATION
android.permission.ACCESS_BACKGROUND_LOCATION
android.permission.READ_SMS
android.permission.RECEIVE_SMS
android.permission.SEND_SMS
android.permission.READ_CONTACTS
android.permission.READ_CALL_LOG
android.permission.WRITE_CALL_LOG
android.permission.CALL_PHONE
android.permission.ANSWER_PHONE_CALLS
android.permission.READ_PHONE_STATE
android.permission.READ_PHONE_NUMBERS
android.permission.READ_CALENDAR
android.permission.WRITE_CALENDAR
android.permission.ACTIVITY_RECOGNITION
android.permission.BODY_SENSORS
android.permission.BLUETOOTH_CONNECT
android.permission.BLUETOOTH_SCAN
android.permission.POST_NOTIFICATIONS
android.permission.READ_MEDIA_AUDIO
"
for perm in $PERMS; do
    run "pm grant $perm" pm grant "$PKG" "$perm"
done

log "grant pass complete"
exit 0
