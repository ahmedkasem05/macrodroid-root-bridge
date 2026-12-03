#!/system/bin/sh
# uninstall.sh - run by KernelSU when this module is removed.
#
# Removes runtime state (heartbeat, logs, watchdog lock) so a later reinstall
# starts clean. Deliberately RETAINS /data/adb/mdbridge-backup: the macro
# backups are the user's data safety net and must survive an uninstall
# (delete them manually if they are ever unwanted). Also leaves the
# mdbridge.DISABLE kill-switch flag alone: if someone set it during a rescue,
# removing the module must not silently re-arm anything - and the companion
# Vector module is a separate uninstall anyway.
# Always exits 0.

STATE_DIR="/data/local/tmp/mdbridge"

rm -f "$STATE_DIR/heartbeat" 2>/dev/null
rm -f "$STATE_DIR/watchdog.log" 2>/dev/null
rm -f "$STATE_DIR/grants.log" 2>/dev/null
rm -rf "$STATE_DIR/watchdog.lock" 2>/dev/null
# Heartbeat written by the Vector module inside the app's own data dir.
rm -f /data/data/com.arlosoft.macrodroid/files/mdbridge-heartbeat 2>/dev/null

exit 0
