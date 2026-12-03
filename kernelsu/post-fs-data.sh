#!/system/bin/sh
# post-fs-data.sh - earliest boot stage. Deliberately minimal.
#
# Only prepares the state directory the watchdog, grants and the Vector
# module's kill-switch all share. Anything heavier belongs in service.sh
# (late-start), because a slow post-fs-data script delays the whole boot.
# Must always exit 0 immediately.

mkdir -p /data/local/tmp/mdbridge 2>/dev/null
exit 0
