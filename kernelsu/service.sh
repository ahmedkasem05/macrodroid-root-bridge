#!/system/bin/sh
# service.sh - KernelSU late-start service entry + MacroDroid watchdog daemon.
#
# Part of the MacroDroid Root Bridge (Layer 0, KernelSU).
# Design contract (docs/DESIGN.md section 4.3):
#   * Direct SIGKILL from a root shell CANNOT be vetoed by any Java hook.
#     This watchdog is the answer to that vector: it notices the death and
#     relaunches MacroDroid's foreground service. Macros live on disk, so a
#     restart loses nothing but a few seconds of trigger coverage.
#   * The AMS veto hooks (Layer 2, Vector module) stop `am force-stop` and
#     its stopped-state damage, which a watchdog alone could not undo.
#     Neither half suffices alone; together they cover the kill vectors.
#
# Defensive by contract: this script runs at boot. It must never hang boot,
# never busy-loop, and never exit non-zero. The daemon detaches immediately;
# the parent script returns at once.

MODDIR="${0%/*}"
PKG="com.arlosoft.macrodroid"
SVC="$PKG/com.arlosoft.macrodroid.MacroDroidService"
STATE_DIR="/data/local/tmp/mdbridge"
BACKUP_DIR="/data/adb/mdbridge-backup"
LOG="$STATE_DIR/watchdog.log"
HEARTBEAT="$STATE_DIR/heartbeat"
# Written by the Vector module INSIDE MacroDroid's process (epoch seconds,
# rewritten every ~20 s). Watchdog liveness ($HEARTBEAT above) only proves THIS
# script is running; this file proves MacroDroid itself is not frozen/wedged.
APP_HB="/data/data/$PKG/files/mdbridge-heartbeat"
APP_HB_STALE=90   # seconds; 4+ missed beats. Doze/CPU stalls stay well under this.
DISABLE_FLAG="/data/local/tmp/mdbridge.DISABLE"

mkdir -p "$STATE_DIR" "$BACKUP_DIR" 2>/dev/null

log() {
    echo "$(date '+%Y-%m-%d %H:%M:%S') watchdog: $*" >> "$LOG" 2>/dev/null
    # Keep the log bounded (last ~200 KB) so a long uptime cannot fill /data.
    if [ -f "$LOG" ]; then
        size=$(wc -c < "$LOG" 2>/dev/null || echo 0)
        if [ "$size" -gt 204800 ] 2>/dev/null; then
            tail -c 102400 "$LOG" > "$LOG.tmp" 2>/dev/null && mv "$LOG.tmp" "$LOG" 2>/dev/null
        fi
    fi
}

pkg_installed() {
    # PackageManager knows the package regardless of lock state; the
    # /data/app glob is a fallback that reads only device-encrypted
    # storage. A bare [ -d /data/data/$PKG ] is NOT reliable before the
    # first unlock: credential-encrypted app dirs may not stat until the
    # user unlocks, which would fake a "not installed" verdict.
    if [ -n "$(pm path "$PKG" 2>/dev/null)" ]; then
        return 0
    fi
    for d in /data/app/*/"$PKG"-* /data/app/"$PKG"-*; do
        [ -d "$d" ] && return 0
    done
    return 1
}

backup_macros() {
    # Rolling macro backup: keep the last 7 daily copies of the macro store.
    # The survival work in this project deliberately fights other modules;
    # a data safety net comes first (DESIGN.md section 2). The store lives
    # in credential-encrypted storage, so before the first unlock this
    # silently does nothing - the watchdog loop calls it again once
    # MacroDroid is actually running (which proves storage is unlocked).
    # MacroDroid 6.2.9 keeps macros in the files/macros/ DIRECTORY (verified
    # on-device 2026-12-03), not in a single macros.json - the old file
    # check never matched, so this backup silently never ran. The legacy
    # file branch stays as a fallback for other versions. Copies go to a
    # temp name and are moved into place, so an interrupted copy can never
    # leave a partial backup that blocks the day's retry.
    MACROS_DIR="/data/data/$PKG/files/macros"
    MACROS_FILE="/data/data/$PKG/files/macros.json"
    day=$(date '+%Y%m%d' 2>/dev/null)
    [ -n "$day" ] || return 0
    if [ -d "$MACROS_DIR" ] && [ -n "$(ls -A "$MACROS_DIR" 2>/dev/null)" ]; then
        if [ ! -d "$BACKUP_DIR/macros-$day" ]; then
            rm -rf "$BACKUP_DIR/.tmp-macros" 2>/dev/null
            if cp -r "$MACROS_DIR" "$BACKUP_DIR/.tmp-macros" 2>/dev/null; then
                rm -rf "$BACKUP_DIR/macros-$day" 2>/dev/null
                mv "$BACKUP_DIR/.tmp-macros" "$BACKUP_DIR/macros-$day" 2>/dev/null
                # Prune: keep newest 7 (the */ pattern matches dirs only,
                # never the .json files below).
                ls -dt "$BACKUP_DIR"/macros-*/ 2>/dev/null | tail -n +8 | \
                    while IFS= read -r old; do rm -rf "$old" 2>/dev/null; done
                log "macro backup written (macros-$day/)"
            fi
        fi
    elif [ -f "$MACROS_FILE" ] && [ ! -f "$BACKUP_DIR/macros-$day.json" ]; then
        if cp "$MACROS_FILE" "$BACKUP_DIR/.tmp-macros.json" 2>/dev/null; then
            mv "$BACKUP_DIR/.tmp-macros.json" "$BACKUP_DIR/macros-$day.json" 2>/dev/null
            # Prune: keep newest 7.
            ls -t "$BACKUP_DIR"/macros-*.json 2>/dev/null | tail -n +8 | \
                while IFS= read -r old; do rm -f "$old" 2>/dev/null; done
            log "macro backup written (macros-$day.json)"
        fi
    fi
}

# --- One-shot boot duties (run inline, fast, then return) --------------------

# Silent grants (idempotent; grants.sh guards every command itself).
if [ -f "$MODDIR/grants.sh" ]; then
    sh "$MODDIR/grants.sh" >/dev/null 2>&1
fi

backup_macros

# --- Watchdog daemon (detached) ----------------------------------------------
# Single-instance guard: a lock dir claimed atomically with mkdir.
LOCK="$STATE_DIR/watchdog.lock"
if ! mkdir "$LOCK" 2>/dev/null; then
    # A previous instance may have died without cleaning up. If the recorded
    # PID is gone, reclaim the lock; otherwise another daemon is alive.
    oldpid=$(cat "$LOCK/pid" 2>/dev/null)
    # Trust the recorded pid only if it is alive AND its cmdline is this
    # module's service script - a bare kill -0 also succeeds when the pid
    # number was reused by an unrelated process.
    if [ -n "$oldpid" ] && kill -0 "$oldpid" 2>/dev/null && \
       grep -q 'service\.sh' "/proc/$oldpid/cmdline" 2>/dev/null; then
        exit 0
    fi
    rm -rf "$LOCK" 2>/dev/null
    mkdir "$LOCK" 2>/dev/null || exit 0
fi

(
    fails=0
    notified=0
    grants_rerun=0
    hb_seen=0      # 1 once a fresh app heartbeat was observed this daemon run
    last_pid=""
    last_grants=0  # epoch of the last grants pass triggered by this loop
    stale_strikes=0
    while true; do
        # Kill-switch: if the flag file exists, idle. The same flag disables
        # the Vector hooks at install time (DESIGN.md section 5.3); here it
        # also parks the watchdog so a rescue session is fully quiet.
        if [ -f "$DISABLE_FLAG" ]; then
            sleep 30
            continue
        fi

        pid=$(pidof "$PKG" 2>/dev/null)
        pid=${pid%% *}   # one pid only, in case pidof ever lists several
        if [ -n "$pid" ]; then
            # Alive: refresh heartbeat, re-pin OOM score so LMK pressure
            # treats the engine as near-unkillable (DESIGN.md section 4.3).
            date '+%s' > "$HEARTBEAT" 2>/dev/null
            echo -900 > "/proc/$pid/oom_score_adj" 2>/dev/null
            fails=0
            # First sighting after boot proves credential-encrypted
            # storage is unlocked (the app process exists). Re-run the
            # boot duties that may silently no-op pre-unlock: the silent
            # grants (idempotent) and the daily macro backup.
            # Also after every restart of the app process (an update, a crash,
            # a relaunch), because an update can reset grants and appops; at
            # most once per 10 minutes so a crash loop cannot spam pm/appops.
            gnow=$(date '+%s' 2>/dev/null)
            case "$gnow" in ''|*[!0-9]*) gnow=0 ;; esac
            if [ "$grants_rerun" != 1 ] || { [ "$pid" != "$last_pid" ] && [ $((gnow - last_grants)) -ge 600 ]; }; then
                grants_rerun=1
                last_grants=$gnow
                if [ -f "$MODDIR/grants.sh" ]; then
                    sh "$MODDIR/grants.sh" >/dev/null 2>&1
                fi
            fi
            last_pid="$pid"
            backup_macros
            # Freeze/wedge detection (pid alive, heartbeat stale). Only armed
            # after a FRESH beat was seen this run, so a missing Vector module,
            # a disabled hook or a pre-unlock boot can never trigger it.
            now=$(date '+%s' 2>/dev/null)
            beat=$(cat "$APP_HB" 2>/dev/null)
            case "$beat" in ''|*[!0-9]*) beat="" ;; esac
            case "$now" in ''|*[!0-9]*) now="" ;; esac
            if [ -n "$beat" ] && [ -n "$now" ]; then
                age=$((now - beat))
                if [ "$age" -le "$APP_HB_STALE" ]; then
                    if [ "$hb_seen" != 1 ]; then
                        log "app heartbeat seen; freeze detection armed"
                    fi
                    hb_seen=1
                    stale_strikes=0
                elif [ "$hb_seen" = 1 ]; then
                    stale_strikes=$((stale_strikes + 1))
                    # Three consecutive stale checks (~45 s) before acting: after
                    # a deep-sleep wake the app's beat thread needs up to ~20 s to
                    # write again, so one or two stale reads are normal.
                    if [ "$stale_strikes" -ge 3 ]; then
                        log "app heartbeat stale (${age}s) with pid $pid alive: frozen or wedged; poking service"
                        am start-foreground-service -n "$SVC" >/dev/null 2>&1
                        stale_strikes=0
                        # Disarm until a fresh beat is seen again: if the beat
                        # never returns (module disabled, hook gone) this must
                        # not poke the service every 45 s forever.
                        hb_seen=0
                    fi
                fi
            fi
            sleep 15
        else
            # Process gone: forget the heartbeat state, the new process
            # must prove itself with a fresh beat again.
            hb_seen=0
            stale_strikes=0
            # Package not installed at all: retrying `am` every minute
            # forever is pointless noise. Log once, then re-check every 5
            # minutes until it appears.
            if ! pkg_installed; then
                if [ "$notified" != 1 ]; then
                    log "MacroDroid not installed; watchdog idling"
                    notified=1
                fi
                sleep 300
                continue
            fi
            notified=0
            # Dead (SIGKILL, crash, or a killer module): relaunch the FGS.
            # The service start also un-freezes / un-stops the package as a
            # side effect on most builds.
            log "MacroDroid process not found; relaunching (fail #$fails)"
            am start-foreground-service -n "$SVC" >/dev/null 2>&1
            fails=$((fails + 1))
            # Exponential-ish backoff, capped: 15s, 30s, 60s, 60s...
            # Prevents a boot-loop-style spin if the app itself is broken.
            if [ "$fails" -ge 3 ]; then
                sleep 60
            elif [ "$fails" -ge 2 ]; then
                sleep 30
            else
                sleep 15
            fi
        fi
    done
) >/dev/null 2>&1 &
# Record the daemon's REAL pid ($! = the background subshell). The subshell
# cannot do this itself: $$ inside ( ) expands to the parent's pid, which
# exits at once - a stale pid file would make the single-instance guard
# reclaim the lock on every service.sh re-run and spawn duplicate daemons.
echo $! > "$LOCK/pid" 2>/dev/null
log "daemon started (pid $!)"

# Parent returns immediately; boot is never blocked by this script.
exit 0
