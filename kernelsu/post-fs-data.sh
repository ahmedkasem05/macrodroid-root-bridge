#!/system/bin/sh
# post-fs-data.sh - earliest boot stage. Deliberately minimal.
#
# Only prepares the state directory the watchdog, grants and the Vector
# module's kill-switch all share. Anything heavier belongs in service.sh
# (late-start), because a slow post-fs-data script delays the whole boot.
# Must always exit 0 immediately.

mkdir -p /data/local/tmp/mdbridge 2>/dev/null

# The watchdog's single-instance lock must not survive a reboot: the pid it
# records belongs to a dead boot, and if that pid number has since been
# reused by an unrelated process, the lock check in service.sh would see it
# "alive" and wrongly suppress the watchdog for the whole boot. Clearing the
# lock here (post-fs-data runs before the late-start service stage) makes
# every boot start from a clean slate; within a boot, the lock still guards
# against duplicate daemons.
rm -rf /data/local/tmp/mdbridge/watchdog.lock 2>/dev/null
exit 0
