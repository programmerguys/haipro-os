#!/system/bin/sh
# SPDX-License-Identifier: Apache-2.0
#
# haipro-shell-guard: the on-device guard of the Live-OS shell warm-cut lane (docs/live-os/shell-lane.md, spec §2.4,
# §2.5). Installed as /system_ext/bin/haipro-shell-guard; started by init at boot (haipro-shell-guard.rc) and by
# `haipro live shell` over adb (later by the broker's shell/* family, B4).
#
#   haipro-shell-guard golden   <unit>                       capture the golden copy (idempotent, never overwritten)
#   haipro-shell-guard stage    <unit> <apk> <sha256>         copy a candidate into stage/
#   haipro-shell-guard cut      <unit> [--detach] [--class code-only|res-drift|manifest] [--id ID] [--pusher WHO]
#   haipro-shell-guard status   [<unit>] [--id ID]            one JSON line
#   haipro-shell-guard rollback <unit> [prev|golden]
#   haipro-shell-guard recover  [<unit>]                      finish a trial whose guard died (also run by boot)
#   haipro-shell-guard boot | boot-ok                         boot guard (post-fs-data / sys.boot_completed=1)
#
# Exit codes: 0 committed / done; 10 rolled back to prev; 11 rolled back to golden; 12 rolled back but the probe still
# failed (stop && start was run); 20 precondition failed, nothing changed; 1 other error.
#
# Rules this file keeps (it is part of the self-healing kernel, spec §0.5; changing it is a slow-lane change):
#   * POSIX sh + toybox only (no awk, no bash-isms). Arithmetic stays small: Android's mksh is 32-bit, so time is
#     milliseconds since this script started, never since the epoch.
#   * pending.json is written and synced before anything is touched; the target path always holds a whole APK (copy
#     or hard-link next to it, then rename in the same directory); every step is safe to repeat after kill -9.
#   * The rollback rungs live beside the target as hard links (.haipro-prev, .haipro-golden), so a rollback is
#     ln + rename on one filesystem, never a 43 MB copy across partitions. Without hard links it falls back to copies.
#   * Decisions after a crash use the target's actual sha256, not the recorded phase.
#   * One mutating guard at a time (mkdir lock with dead-owner takeover). A second cut is refused with LOCKED.
#   * Every external command that can block (probe, pm, am, cmd) runs under a deadline.

GUARD_VERSION=1
ROOT=${HAIPRO_SHELL_ROOT:-/data/haipro/shell}
TICK=${HAIPRO_SHELL_TICK:-0.1}
START_MS=${HAIPRO_SHELL_START_MS:-5000}
SOFT_WAIT_MS=${HAIPRO_SHELL_SOFT_WAIT_MS:-60000}
BLANK_READS=${HAIPRO_SHELL_BLANK_READS:-3} # consecutive empty pidof reads of a still-live pid that count as a flap
HISTORY_MAX=16
UNITS="systemui launcher"
SELF=$0
LOCK="$ROOT/.lock"
LOCKED_BY_ME=0
CLOCK_T0=""

# ---------------------------------------------------------------- units (mirror of units.json; a test keeps them equal)

unit_load() {
  case "$1" in
    systemui)
      U_PKG=com.android.systemui
      U_PROC=com.android.systemui
      U_RESTART="kill"
      U_PROBE="cmd statusbar island state"
      U_EXPECT=json
      U_PROBE_MS=3000
      U_COMMIT_MS=10000
      ;;
    launcher)
      U_PKG=com.android.launcher3
      U_PROC=com.android.launcher3
      U_RESTART="force-stop"
      U_PROBE="dumpsys activity service com.android.quickstep.TouchInteractionService"
      U_EXPECT="contains:SERVICE com.android.launcher3/com.android.quickstep.TouchInteractionService"
      U_PROBE_MS=3000
      U_COMMIT_MS=10000
      ;;
    *) return 1 ;;
  esac
  U=$1
  [ -n "${HAIPRO_SHELL_PROBE_MS:-}" ] && U_PROBE_MS=$HAIPRO_SHELL_PROBE_MS
  [ -n "${HAIPRO_SHELL_COMMIT_MS:-}" ] && U_COMMIT_MS=$HAIPRO_SHELL_COMMIT_MS
  UDIR="$ROOT/$U"
  return 0
}

# ---------------------------------------------------------------- small helpers

# Milliseconds since the first call (monotonic where /proc/uptime exists).
clock_raw() {
  if [ -r /proc/uptime ]; then
    read -r _cup _crest < /proc/uptime
    _cs=${_cup%%.*}
    _cf=${_cup#*.}
    _cf=${_cf%"${_cf#??}"}
    while [ "${_cf#0}" != "$_cf" ]; do _cf=${_cf#0}; done
    CLOCK_S=$_cs
    CLOCK_MS=$(( ${_cf:-0} * 10 ))
    return
  fi
  _cn=$(date +%s%N 2>/dev/null)
  case "$_cn" in
    *[!0-9]* | '') CLOCK_S=$(date +%s); CLOCK_MS=0 ;;
    *)
      if [ ${#_cn} -ge 16 ]; then
        CLOCK_S=${_cn%?????????}
        _cr=${_cn#"$CLOCK_S"}
        _cr=${_cr%??????}
        while [ "${_cr#0}" != "$_cr" ]; do _cr=${_cr#0}; done
        CLOCK_MS=${_cr:-0}
      else
        CLOCK_S=$(date +%s); CLOCK_MS=0
      fi
      ;;
  esac
}

now_ms() { # called in $(...) subshells: CLOCK_T0 is fixed once in main
  clock_raw
  echo $(( (CLOCK_S - CLOCK_T0) * 1000 + CLOCK_MS ))
}

wall_ms() { echo "$(date +%s)000"; }

log() {
  [ -n "${UDIR:-}" ] && [ -d "$UDIR" ] || return 0
  printf '%s %s %s\n' "$(date +%s)" "$$" "$*" >> "$UDIR/guard.log" 2>/dev/null
  _sz=$(stat -c %s "$UDIR/guard.log" 2>/dev/null || echo 0)
  if [ "${_sz:-0}" -gt 262144 ]; then
    tail -c 131072 "$UDIR/guard.log" > "$UDIR/guard.log.tmp" 2>/dev/null && mv -f "$UDIR/guard.log.tmp" "$UDIR/guard.log"
  fi
}

# A detached cut reports through results/<id>.json, so its refusals and errors are written there too.
note_outcome() { # outcome code detail
  [ "${RECORD_REFUSALS:-0}" = 1 ] && [ -n "${CUT_ID:-}" ] && [ -d "$UDIR" ] || return 0
  [ -f "$UDIR/results/$CUT_ID.json" ] && return 0
  mkdir -p "$UDIR/results"
  printf '{"id":"%s","op":"cut","unit":"%s","outcome":"%s","code":"%s","detail":"%s","exit":%s,"atMs":%s,"guard":%s}\n' \
    "$CUT_ID" "$U" "$1" "$2" "$3" "$4" "$(wall_ms)" "$GUARD_VERSION" > "$UDIR/results/$CUT_ID.json.tmp" 2>/dev/null &&
    mv -f "$UDIR/results/$CUT_ID.json.tmp" "$UDIR/results/$CUT_ID.json"
}

reject() { # code detail
  printf '{"ok":false,"code":"%s","detail":"%s"}\n' "$1" "$2"
  log "reject $1 $2"
  note_outcome rejected "$1" "$2" 20
  lock_release
  exit 20
}

fail() { # code detail
  printf '{"ok":false,"code":"%s","detail":"%s"}\n' "$1" "$2"
  log "error $1 $2"
  note_outcome error "$1" "$2" 1
  lock_release
  exit 1
}

sha_of() { # file -> sha256 or empty
  [ -f "$1" ] || { echo ""; return; }
  _h=$(sha256sum "$1" 2>/dev/null) || { echo ""; return; }
  echo "${_h%% *}"
}

is_sha() { case "$1" in *[!0-9a-f]*) return 1 ;; esac; [ ${#1} -eq 64 ]; }
is_token() { case "$1" in '' | *[!A-Za-z0-9._:@-]*) return 1 ;; esac; [ ${#1} -le 64 ]; }
is_path() { case "$1" in /*) ;; *) return 1 ;; esac; case "$1" in *[!A-Za-z0-9._/@+-]* | */../* | */..) return 1 ;; esac; return 0; }

# Flushes the filesystem holding $1 (toybox `sync -f`, syncfs); falls back to a global sync.
sync_fs() {
  sync -f "${1:-/}" 2>/dev/null || sync
}

write_atomic() { # path content: tmp file in the same directory, synced, renamed over the target
  _wt="$1.tmp.$$"
  printf '%s\n' "$2" > "$_wt" || return 1
  sync_fs "$_wt"
  mv -f "$_wt" "$1"
}

json_get() { # file key -> value of "key":"v" or "key":n written by this script (single line, no escapes)
  [ -f "$1" ] || return 0
  sed -n "s/.*\"$2\":\"\{0,1\}\([^\",}]*\).*/\1/p" "$1" | head -n 1
}

# Runs "$@" with a deadline in ms; the command is killed when it overruns (exit 124/137).
run_to() {
  _ms=$1
  shift
  [ "$_ms" -lt 1 ] && _ms=1
  _d="$(( _ms / 1000 )).$(printf '%03d' $(( _ms % 1000 )))"
  if command -v timeout >/dev/null 2>&1; then
    timeout -s KILL "$_d" "$@"
    return $?
  fi
  "$@" &
  _p=$!
  ( sleep "$_d"; kill -9 "$_p" 2>/dev/null ) &
  _w=$!
  wait "$_p"
  _rc=$?
  kill "$_w" 2>/dev/null
  return $_rc
}

pid_of_unit() {
  _p=$(pidof "$U_PROC" 2>/dev/null)
  echo "${_p%% *}"
}

alive() { [ -n "$1" ] && kill -0 "$1" 2>/dev/null; }

unit_pid_alive() { [ -n "$1" ] && env kill -0 "$1" 2>/dev/null; } # same kill binary restart_unit signals with

# ---------------------------------------------------------------- lock (one mutating guard at a time)

lock_owner_alive() { # pid
  alive "$1" || return 1
  # A reused pid that is not a guard does not hold the lock.
  if [ -r "/proc/$1/cmdline" ]; then
    tr '\0' ' ' < "/proc/$1/cmdline" 2>/dev/null | grep -q 'haipro-shell-guard\|guard\.sh' || return 1
  fi
  return 0
}

lock_acquire() {
  mkdir -p "$ROOT" || fail GUARD_NO_ROOT "$ROOT"
  _lk_tries=0
  while ! mkdir "$LOCK" 2>/dev/null; do
    _lk_owner=$(cat "$LOCK/pid" 2>/dev/null)
    if [ -n "$_lk_owner" ] && lock_owner_alive "$_lk_owner"; then
      reject LOCKED "guard $_lk_owner is running"
    fi
    _lk_tries=$((_lk_tries + 1))
    if [ -z "$_lk_owner" ] && [ "$_lk_tries" -lt 20 ]; then
      sleep "$TICK" # the owner may be between mkdir and writing its pid
      continue
    fi
    # Dead owner: take over under a second lock so two takers cannot remove each other's fresh lock.
    if mkdir "$LOCK.steal" 2>/dev/null; then
      echo $$ > "$LOCK.steal/pid"
      _lk_again=$(cat "$LOCK/pid" 2>/dev/null)
      if [ "$_lk_again" = "$_lk_owner" ]; then rm -rf "$LOCK"; fi
      rm -rf "$LOCK.steal"
    else
      _lk_sowner=$(cat "$LOCK.steal/pid" 2>/dev/null)
      if [ -n "$_lk_sowner" ] && ! alive "$_lk_sowner"; then rm -rf "$LOCK.steal"; fi
      if [ -z "$_lk_sowner" ] && [ "$_lk_tries" -gt 100 ]; then rm -rf "$LOCK.steal"; fi
      sleep "$TICK"
    fi
    [ "$_lk_tries" -gt 200 ] && fail LOCK_STUCK "$LOCK"
  done
  echo $$ > "$LOCK/pid"
  LOCKED_BY_ME=1
}

lock_release() {
  if [ "$LOCKED_BY_ME" = 1 ]; then
    rm -rf "$LOCK"
    LOCKED_BY_ME=0
  fi
}

# ---------------------------------------------------------------- per-unit records

apk_name() { json_get "$UDIR/golden.json" apk; }
golden_sha() { json_get "$UDIR/golden.json" sha256; }
golden_target() { json_get "$UDIR/golden.json" path; }
golden_apk() { echo "$UDIR/golden/$(apk_name)"; }
prev_apk() { echo "$UDIR/prev/$(apk_name)"; }

# Rungs beside the target (same directory = same filesystem). Hard links of an APK that was in service, so making one
# and putting one back are both ln + rename. The names must not end in .apk: PackageManager parses every *.apk in a
# package directory as a split of that package.
cache_dir() { _cd=$(golden_target); echo "${_cd%/*}"; }
prev_cache() { echo "$(cache_dir)/.haipro-prev"; }
golden_cache() { echo "$(cache_dir)/.haipro-golden"; }

# The caller syncs: a cut's install_file syncs the target's filesystem before its rename, golden capture right after.
cache_link() { # src dst: dst becomes a hard link of src (tmp + rename, so dst is whole or absent after kill -9)
  rm -f "$2.tmp"
  ln "$1" "$2.tmp" 2>/dev/null || { rm -f "$2.tmp"; return 1; }
  mv -f "$2.tmp" "$2" || { rm -f "$2.tmp"; return 1; }
}

# Where the bytes of a rung are: the link beside the target first, then the copy under $ROOT; empty when neither
# holds the expected sha (an in-place write to the target also changes a link that shares its inode).
prev_src() { # sha
  for _ps in "$(prev_cache)" "$(prev_apk)"; do
    [ "$(sha_of "$_ps")" = "$1" ] && { echo "$_ps"; return 0; }
  done
  echo ""
}

golden_src() {
  _gs_want=$(golden_sha)
  for _gs in "$(golden_cache)" "$(golden_apk)"; do
    [ "$(sha_of "$_gs")" = "$_gs_want" ] && { echo "$_gs"; return 0; }
  done
  echo ""
}

# Puts golden beside the target: a link while the target still holds golden, otherwise one copy from golden/
# (off the recovery path: capture time or before a cut is armed). Never fails the caller.
golden_cache_ensure() {
  _ge_c=$(golden_cache)
  _ge_sha=$(golden_sha)
  [ "$(sha_of "$_ge_c")" = "$_ge_sha" ] && return 0
  _ge_t=$(golden_target)
  if [ "$(sha_of "$_ge_t")" = "$_ge_sha" ] && cache_link "$_ge_t" "$_ge_c"; then
    sync_fs "$_ge_c"
    log "golden linked beside the target"
    return 0
  fi
  rm -f "$_ge_c.tmp"
  if cp "$(golden_apk)" "$_ge_c.tmp" 2>/dev/null && sync_fs "$_ge_c.tmp" && mv -f "$_ge_c.tmp" "$_ge_c" &&
    [ "$(sha_of "$_ge_c")" = "$_ge_sha" ]; then
    log "golden copied beside the target"
    return 0
  fi
  rm -f "$_ge_c.tmp" "$_ge_c"
  log "no golden beside the target; rollbacks copy from $UDIR/golden"
  return 0
}

quarantined() { [ -n "$1" ] && [ -f "$UDIR/quarantine" ] && grep -qx "$1" "$UDIR/quarantine"; }

quarantine_add() { # sha: never the golden copy or the APK we would fall back to
  [ -n "$1" ] || return 0
  [ "$1" = "$(golden_sha)" ] && return 0
  [ "$1" = "$(cat "$UDIR/prev.sha" 2>/dev/null)" ] && return 0
  quarantined "$1" && return 0
  echo "$1" >> "$UDIR/quarantine"
  sync_fs "$ROOT"
}

json_list_lines() { # file [max] -> comma-joined lines (each line already JSON)
  [ -f "$1" ] || return 0
  _first=1
  tail -n "${2:-1000}" "$1" | while IFS= read -r _l; do
    [ -n "$_l" ] || continue
    if [ $_first = 1 ]; then printf '%s' "$_l"; _first=0; else printf ',%s' "$_l"; fi
  done
}

json_str_lines() { # file -> comma-joined quoted lines
  [ -f "$1" ] || return 0
  _first=1
  while IFS= read -r _l; do
    [ -n "$_l" ] || continue
    if [ $_first = 1 ]; then printf '"%s"' "$_l"; _first=0; else printf ',"%s"' "$_l"; fi
  done < "$1"
}

unit_state_json() {
  _active=$(cat "$UDIR/active" 2>/dev/null)
  _last=$(cat "$UDIR/last.json" 2>/dev/null)
  _us_pc=false; _us_gc=false
  if [ -f "$UDIR/golden.json" ]; then
    [ -f "$(prev_cache)" ] && _us_pc=true
    [ -f "$(golden_cache)" ] && _us_gc=true
  fi
  printf '{"unit":"%s","package":"%s","active":"%s","goldenSha":"%s","prevSha":"%s","target":"%s","linked":{"prev":%s,"golden":%s},"quarantine":[%s],"history":[%s],"lastResult":%s}' \
    "$U" "$U_PKG" "${_active:-golden}" "$(golden_sha)" "$(cat "$UDIR/prev.sha" 2>/dev/null)" "$(golden_target)" "$_us_pc" "$_us_gc" \
    "$(json_str_lines "$UDIR/quarantine")" "$(json_list_lines "$UDIR/history" "$HISTORY_MAX")" "${_last:-null}"
}

record_result() { # json: last.json, history (capped), results/<id>.json, state.json
  write_atomic "$UDIR/last.json" "$1"
  echo "$1" >> "$UDIR/history"
  _rr_n=$(wc -l < "$UDIR/history" | tr -d ' ')
  if [ "${_rr_n:-0}" -gt "$HISTORY_MAX" ]; then
    tail -n "$HISTORY_MAX" "$UDIR/history" > "$UDIR/history.tmp" && mv -f "$UDIR/history.tmp" "$UDIR/history"
  fi
  if [ -n "${CUT_ID:-}" ]; then
    mkdir -p "$UDIR/results"
    write_atomic "$UDIR/results/$CUT_ID.json" "$1"
    # keep the newest results only (ids are tokens: no spaces or newlines)
    # shellcheck disable=SC2012 # find has no portable mtime sort in toybox
    ls -t "$UDIR/results" 2>/dev/null | tail -n +$((HISTORY_MAX + 1)) | while IFS= read -r _rr_f; do
      rm -f "$UDIR/results/$_rr_f"
    done
  fi
  write_atomic "$UDIR/state.json" "$(unit_state_json)"
}

# ---------------------------------------------------------------- file swap

# Puts $1 (expected sha $2) at the target [$3 = trusted: skip the pre-checks]: hard-link (a rung beside the target) or
# copy it beside the target as .<name>.next with the target's owner/mode/label, sync, rename in the same directory,
# verify.
install_file() {
  _if_src=$1
  _if_want=$2
  _if_tgt=$(golden_target)
  _if_dir=${_if_tgt%/*}
  _if_next="$_if_dir/.${_if_tgt##*/}.next"
  [ -f "$_if_src" ] || return 1
  if [ "${3:-}" != trusted ]; then # trusted: the caller has just hashed both (keeps a large APK off the hot path)
    [ "$(sha_of "$_if_src")" = "$_if_want" ] || return 1
    if [ "$(sha_of "$_if_tgt")" = "$_if_want" ]; then rm -f "$_if_next"; return 0; fi
  fi
  _if_owner=$(json_get "$UDIR/golden.json" owner)
  _if_mode=$(json_get "$UDIR/golden.json" mode)
  _if_label=$(json_get "$UDIR/golden.json" label)
  if [ -f "$_if_tgt" ]; then
    _if_owner=$(stat -c %u:%g "$_if_tgt" 2>/dev/null || echo "$_if_owner")
    _if_mode=$(stat -c %a "$_if_tgt" 2>/dev/null || echo "$_if_mode")
    _if_label=$(stat -c %C "$_if_tgt" 2>/dev/null || echo "$_if_label")
  fi
  rm -f "$_if_next"
  if [ "${_if_src%/*}" = "$_if_dir" ] && ln "$_if_src" "$_if_next" 2>/dev/null; then
    _if_how="link" # the rung keeps its own name, so it survives the next swap
  else
    rm -f "$_if_next"
    cp "$_if_src" "$_if_next" || { rm -f "$_if_next"; return 1; }
    _if_how="copy"
  fi
  [ -n "$_if_owner" ] && chown "$_if_owner" "$_if_next" 2>/dev/null
  [ -n "$_if_mode" ] && chmod "$_if_mode" "$_if_next" 2>/dev/null
  [ -n "$_if_label" ] && chcon "$_if_label" "$_if_next" 2>/dev/null
  sync_fs "$_if_dir"
  mv -f "$_if_next" "$_if_tgt" || { rm -f "$_if_next"; return 1; }
  sync_fs "$_if_dir"
  [ "$(sha_of "$_if_tgt")" = "$_if_want" ] || return 1
  log "install $_if_how ${_if_src##*/}"
}

oat_stash() { # current oat/ belongs to the APK about to be replaced
  _dir=$(golden_target)
  _dir=${_dir%/*}
  if [ -d "$_dir/oat" ]; then
    rm -rf "$_dir/.oat.prev"
    mv "$_dir/oat" "$_dir/.oat.prev"
  fi
}

oat_restore() { # back to prev: bring its oat/ back; anything else runs from the APK
  _dir=$(golden_target)
  _dir=${_dir%/*}
  if [ -d "$_dir/.oat.prev" ]; then
    rm -rf "$_dir/oat"
    mv "$_dir/.oat.prev" "$_dir/oat"
  fi
}

oat_drop() {
  _dir=$(golden_target)
  _dir=${_dir%/*}
  rm -rf "$_dir/.oat.prev" "$_dir/oat"
}

# ---------------------------------------------------------------- restart + watch

overlay_rebind() { # res-drift: rebuild idmaps of the overlays that target this package
  _ol=$(run_to 5000 cmd overlay list "$U_PKG" 2>/dev/null) || return 0
  printf '%s\n' "$_ol" | sed -n 's/^\[x\] *//p' | while IFS= read -r _o; do
    case "$_o" in '' | *[!A-Za-z0-9._]*) continue ;; esac
    run_to 5000 cmd overlay disable "$_o" >/dev/null 2>&1
    run_to 5000 cmd overlay enable "$_o" >/dev/null 2>&1
    log "overlay rebind $_o"
  done
}

restart_unit() { # mode: kill | force-stop | soft
  T_KILL=$(now_ms)
  case "$1" in
    kill) [ -n "$PID_BEFORE" ] && env kill "$PID_BEFORE" 2>/dev/null ;;
    force-stop) run_to 5000 am force-stop "$U_PKG" >/dev/null 2>&1 ;;
    soft)
      run_to 15000 stop >/dev/null 2>&1
      run_to 15000 start >/dev/null 2>&1
      ;;
  esac
  return 0
}

probe_once() { # remaining_ms
  # shellcheck disable=SC2086 # the probe argv is a fixed word list from unit_load
  _pr_out=$(run_to "$1" $U_PROBE 2>/dev/null) || return 1
  case "$U_EXPECT" in
    json)
      _pr_t=$(printf '%s' "$_pr_out" | tr -d ' \t\r\n')
      case "$_pr_t" in '{'* | '['*) return 0 ;; esac
      return 1
      ;;
    contains:*) printf '%s' "$_pr_out" | grep -qF -- "${U_EXPECT#contains:}" ;;
    *) return 0 ;;
  esac
}

# Watches the unit after a restart. Sets OBS_REASON (no-start | flap | probe), PID_AFTER, T_NEWPID, T_PROBE.
observe() { # start_deadline_ms
  _ob_sd=${1:-$START_MS}
  _ob_t0=$(now_ms)
  PID_AFTER=""
  T_NEWPID=""
  T_PROBE=""
  OBS_REASON=""
  _ob_probed=0
  _ob_blank=0
  while :; do
    _ob_now=$(now_ms)
    _ob_cur=$(pid_of_unit)
    if [ -z "$PID_AFTER" ]; then
      if [ -n "$_ob_cur" ] && [ "$_ob_cur" != "$PID_BEFORE" ]; then
        PID_AFTER=$_ob_cur
        T_NEWPID=$_ob_now
        log "new pid $PID_AFTER"
      elif [ $((_ob_now - _ob_t0)) -ge "$_ob_sd" ]; then
        OBS_REASON=no-start
        return 1
      fi
    fi
    if [ -n "$PID_AFTER" ]; then
      if [ -z "$_ob_cur" ]; then
        # pidof can come back empty for a beat while the process lives (/proc walk race, cmdline rewrite).
        # A pid that is really gone rolls back now; a live one gets BLANK_READS-1 more ticks, then counts as a flap.
        _ob_blank=$((_ob_blank + 1))
        if ! unit_pid_alive "$PID_AFTER"; then
          OBS_REASON=flap
          log "flap $PID_AFTER -> none (exited)"
          return 1
        fi
        if [ $_ob_blank -ge "$BLANK_READS" ]; then
          OBS_REASON=flap
          log "flap $PID_AFTER -> none ($_ob_blank empty reads)"
          return 1
        fi
        log "pidof empty, $PID_AFTER still alive ($_ob_blank/$BLANK_READS)"
        sleep "$TICK"
        continue
      fi
      _ob_blank=0
      if [ "$_ob_cur" != "$PID_AFTER" ]; then
        OBS_REASON=flap
        log "flap $PID_AFTER -> $_ob_cur"
        return 1
      fi
      if [ $_ob_probed = 0 ]; then
        _ob_left=$((U_PROBE_MS - (_ob_now - T_NEWPID)))
        if [ $_ob_left -le 0 ]; then
          OBS_REASON=probe
          return 1
        fi
        if probe_once "$_ob_left"; then
          _ob_probed=1
          T_PROBE=$(now_ms)
          log "probe ok"
          continue # re-check the pid right after the probe
        fi
      elif [ $((_ob_now - T_NEWPID)) -ge "$OBS_COMMIT_MS" ]; then
        return 0
      fi
    fi
    sleep "$TICK"
  done
}

# ---------------------------------------------------------------- rollback ladder

# Installs one rung (src already resolved to the expected sha, or empty), restarts, watches it to the end of a commit
# window.
try_rung() { # src sha mode prev|golden
  install_file "$1" "$2" trusted || { log "install ${4} rung failed"; return 1; }
  if [ "$4" = prev ]; then oat_restore; else oat_drop; fi
  PID_BEFORE=$(pid_of_unit)
  restart_unit "$3"
  OBS_COMMIT_MS=$U_PROBE_MS # a rung only has to come up and pass the probe
  observe "$START_MS"
}

# golden -> stop && start on golden. Sets OUTCOME, EXIT, T_RECOVERED.
golden_or_soft() { # restart_mode
  if try_rung "$(golden_src)" "$(golden_sha)" "$1" golden; then
    echo golden > "$UDIR/active"
    OUTCOME=rolled_back_golden; EXIT=11; T_RECOVERED=$T_PROBE
    return
  fi
  log "golden failed: $OBS_REASON; stop && start"
  soft_on_golden
}

soft_on_golden() {
  install_file "$(golden_src)" "$(golden_sha)" trusted
  oat_drop
  echo golden > "$UDIR/active"
  PID_BEFORE=$(pid_of_unit)
  restart_unit soft
  OBS_COMMIT_MS=$U_PROBE_MS
  observe "$SOFT_WAIT_MS" >/dev/null 2>&1
  OUTCOME=rolled_back_golden; EXIT=12; T_RECOVERED=""
}

# prev -> golden -> stop && start on golden. Sets OUTCOME, EXIT, T_RECOVERED.
failover() { # candidate_sha restart_mode
  quarantine_add "$1"
  _fo_prev=$(cat "$UDIR/prev.sha" 2>/dev/null)
  _fo_src=""
  [ -n "$_fo_prev" ] && [ "$_fo_prev" != "$1" ] && _fo_src=$(prev_src "$_fo_prev")
  if [ -n "$_fo_src" ]; then
    if try_rung "$_fo_src" "$_fo_prev" "$2" prev; then
      echo "$_fo_prev" > "$UDIR/active"
      OUTCOME=rolled_back_prev; EXIT=10; T_RECOVERED=$T_PROBE
      return
    fi
    log "prev failed: $OBS_REASON"
    if [ "$_fo_prev" = "$(golden_sha)" ]; then
      soft_on_golden # the same bytes just failed; do not try them twice
      return
    fi
  fi
  golden_or_soft "$2"
}

result_json() { # op outcome reason exit
  _ms() { if [ -n "$1" ] && [ -n "$2" ]; then echo $(($2 - $1)); else echo null; fi; }
  printf '{"id":"%s","op":"%s","unit":"%s","sha256":"%s","class":"%s","outcome":"%s","reason":"%s","exit":%s,"pidBefore":"%s","pidAfter":"%s","swapMs":%s,"restartMs":%s,"probeMs":%s,"recoverMs":%s,"totalMs":%s,"pusher":"%s","atMs":%s,"guard":%s}' \
    "${CUT_ID:-}" "$1" "$U" "${CAND_SHA:-}" "${CUT_CLASS:-}" "$2" "$3" "$4" "${PID_ORIG:-}" "${PID_AFTER_CUT:-}" \
    "$(_ms "$T_ARM" "$T_SWAPPED")" "$(_ms "$T_KILL0" "$T_NEWPID0")" "$(_ms "$T_NEWPID0" "$T_PROBE0")" \
    "$(_ms "$T_SWAPPED" "$T_RECOVERED")" "$(_ms "$T_ARM" "$(now_ms)")" "${PUSHER:-}" "$(wall_ms)" "$GUARD_VERSION"
}

# ---------------------------------------------------------------- recovery of a trial nobody is watching

# pending.json exists and its guard is gone: decide by what is actually at the target.
recover_unit() { # live: 1 = processes may be restarted (not at boot)
  [ -f "$UDIR/pending.json" ] || return 0
  _rc_gp=$(json_get "$UDIR/pending.json" guardPid)
  if [ "$1" = 1 ] && [ -n "$_rc_gp" ] && [ "$_rc_gp" != "$$" ] && lock_owner_alive "$_rc_gp"; then
    return 0
  fi
  CUT_ID=$(json_get "$UDIR/pending.json" id)
  CAND_SHA=$(json_get "$UDIR/pending.json" stagedSha)
  CUT_CLASS=$(json_get "$UDIR/pending.json" class)
  PUSHER=$(json_get "$UDIR/pending.json" pusher)
  _rc_psha=$(json_get "$UDIR/pending.json" prevSha)
  _rc_tgt=$(golden_target)
  _rc_now=$(sha_of "$_rc_tgt")
  _rc_dir=${_rc_tgt%/*}
  rm -f "$_rc_dir/.${_rc_tgt##*/}.next"
  T_ARM=""; T_SWAPPED=""; T_KILL0=""; T_NEWPID0=""; T_PROBE0=""; T_RECOVERED=""
  RC_OP=recover
  [ "$1" = 1 ] || RC_OP=boot
  if [ -n "$_rc_psha" ] && [ "$_rc_now" = "$_rc_psha" ]; then
    # Never swapped: put oat/ back and forget the trial.
    oat_restore
    rm -f "$UDIR/pending.json"
    sync_fs "$ROOT"
    record_result "$(result_json "$RC_OP" aborted "${RC_OP}-before-swap" 0)"
    log "$RC_OP: trial ${CUT_ID} never swapped"
    return 0
  fi
  quarantine_add "$CAND_SHA"
  if [ "$1" = 1 ]; then
    _rc_mode=$U_RESTART
    [ "$CUT_CLASS" = manifest ] && _rc_mode=soft
    failover "$CAND_SHA" "$_rc_mode"
    _rc_out=$OUTCOME
  else
    # Boot: zygote is not up yet, a file swap is enough.
    _rc_prev_sha=$(cat "$UDIR/prev.sha" 2>/dev/null)
    _rc_src=""
    [ -n "$_rc_prev_sha" ] && [ "$_rc_prev_sha" != "$CAND_SHA" ] && _rc_src=$(prev_src "$_rc_prev_sha")
    if [ -n "$_rc_src" ] && install_file "$_rc_src" "$_rc_prev_sha" trusted; then
      oat_restore
      echo "$_rc_prev_sha" > "$UDIR/active"
      _rc_out=rolled_back_prev; EXIT=10
    else
      install_file "$(golden_src)" "$(golden_sha)" trusted
      oat_drop
      echo golden > "$UDIR/active"
      _rc_out=rolled_back_golden; EXIT=11
    fi
  fi
  rm -f "$UDIR/pending.json"
  sync_fs "$ROOT"
  record_result "$(result_json "$RC_OP" "$_rc_out" "${RC_OP}-orphan-trial" "$EXIT")"
  log "$RC_OP: trial ${CUT_ID} -> $_rc_out"
  return 0
}

recover_all_live() {
  for _u in $UNITS; do
    unit_load "$_u"
    recover_unit 1
  done
}

# ---------------------------------------------------------------- commands

cmd_golden() {
  lock_acquire
  mkdir -p "$UDIR/golden" "$UDIR/prev" "$UDIR/stage" || fail GUARD_NO_ROOT "$UDIR"
  recover_unit 1
  if [ -f "$UDIR/golden.json" ] && [ "$(sha_of "$(golden_apk)")" = "$(golden_sha)" ]; then
    golden_cache_ensure
    printf '{"ok":true,"created":false,"golden":%s}\n' "$(cat "$UDIR/golden.json")"
    lock_release
    return 0
  fi
  [ -f "$UDIR/golden.json" ] && fail GOLDEN_CORRUPT "$(golden_apk) does not match golden.json"
  _g_pp=$(run_to 10000 pm path "$U_PKG" 2>/dev/null | sed -n 's/^package://p' | head -n 1 | tr -d '\r')
  is_path "$_g_pp" || reject TARGET_UNRESOLVED "pm path $U_PKG"
  [ -f "$_g_pp" ] || reject TARGET_MISSING "$_g_pp"
  _g_name=${_g_pp##*/}
  cp "$_g_pp" "$UDIR/golden/.$_g_name.tmp" || fail COPY_FAILED "$_g_pp"
  sync_fs "$ROOT"
  mv -f "$UDIR/golden/.$_g_name.tmp" "$UDIR/golden/$_g_name"
  _g_sha=$(sha_of "$UDIR/golden/$_g_name")
  [ "$_g_sha" = "$(sha_of "$_g_pp")" ] || { rm -f "$UDIR/golden/$_g_name"; fail COPY_FAILED "sha changed while copying"; }
  _g_json=$(printf '{"unit":"%s","package":"%s","path":"%s","apk":"%s","sha256":"%s","size":%s,"owner":"%s","mode":"%s","label":"%s","capturedAtMs":%s}' \
    "$U" "$U_PKG" "$_g_pp" "$_g_name" "$_g_sha" "$(stat -c %s "$_g_pp")" "$(stat -c %u:%g "$_g_pp")" "$(stat -c %a "$_g_pp")" \
    "$(stat -c %C "$_g_pp" 2>/dev/null)" "$(wall_ms)")
  write_atomic "$UDIR/golden.json" "$_g_json"
  [ -f "$UDIR/active" ] || echo golden > "$UDIR/active"
  golden_cache_ensure
  write_atomic "$UDIR/state.json" "$(unit_state_json)"
  log "golden captured $_g_pp $_g_sha"
  printf '{"ok":true,"created":true,"golden":%s}\n' "$_g_json"
  lock_release
}

cmd_stage() { # apk sha
  is_path "$1" || reject BAD_ARGS "apk path"
  is_sha "$2" || reject BAD_ARGS "sha256"
  lock_acquire
  [ -f "$UDIR/golden.json" ] || reject NO_GOLDEN "run golden first"
  recover_unit 1
  [ -f "$1" ] || reject STAGE_MISSING "$1"
  quarantined "$2" && reject QUARANTINED "$2"
  [ "$(sha_of "$1")" = "$2" ] || reject STAGE_SHA_MISMATCH "$1"
  _s_st="$UDIR/stage/$(apk_name)"
  mkdir -p "$UDIR/stage"
  cp "$1" "$_s_st.tmp" || fail COPY_FAILED "$1"
  sync_fs "$ROOT"
  mv -f "$_s_st.tmp" "$_s_st"
  [ "$(sha_of "$_s_st")" = "$2" ] || { rm -f "$_s_st"; fail COPY_FAILED "stage sha"; }
  write_atomic "$_s_st.sha256" "$2"
  log "staged $2"
  printf '{"ok":true,"unit":"%s","staged":"%s","sha256":"%s"}\n' "$U" "$_s_st" "$2"
  lock_release
}

cmd_cut() { # [--detach] [--class C] [--id ID] [--pusher WHO]
  _cut_detach=0
  CUT_CLASS=code-only
  CUT_ID=""
  PUSHER=""
  while [ $# -gt 0 ]; do
    case "$1" in
      --detach) _cut_detach=1 ;;
      --class) CUT_CLASS=$2; shift ;;
      --id) CUT_ID=$2; shift ;;
      --pusher) PUSHER=$2; shift ;;
      *) reject BAD_ARGS "$1" ;;
    esac
    shift
  done
  case "$CUT_CLASS" in code-only | res-drift | manifest) ;; *) reject BAD_ARGS "class $CUT_CLASS" ;; esac
  [ -n "$CUT_ID" ] || CUT_ID="c$(date +%s)-$$"
  is_token "$CUT_ID" || reject BAD_ARGS "id"
  [ -z "$PUSHER" ] || is_token "$PUSHER" || reject BAD_ARGS "pusher"
  if [ $_cut_detach = 1 ]; then
    # The trial must outlive the caller (adb can drop at any moment): a new session, no terminal, output to the log.
    # Return only once the child is in its own session, or a caller that dies right away takes it along.
    mkdir -p "$UDIR"
    _dt_mark="$UDIR/.detached.$CUT_ID"
    rm -f "$_dt_mark"
    HAIPRO_SHELL_DETACHED_MARK=$_dt_mark setsid sh "$SELF" cut "$U" --class "$CUT_CLASS" --id "$CUT_ID" \
      ${PUSHER:+--pusher "$PUSHER"} < /dev/null >> "$UDIR/guard.log" 2>&1 &
    _dt_i=0
    while [ ! -f "$_dt_mark" ] && [ $_dt_i -lt 100 ]; do
      sleep "$TICK"
      _dt_i=$((_dt_i + 1))
    done
    if [ ! -f "$_dt_mark" ]; then fail DETACH_FAILED "the detached guard did not start"; fi
    rm -f "$_dt_mark"
    printf '{"ok":true,"detached":true,"unit":"%s","id":"%s"}\n' "$U" "$CUT_ID"
    return 0
  fi
  # A hang-up (adb gone) or Ctrl-C on the caller must not stop a trial half way.
  trap '' HUP INT PIPE
  if [ -n "${HAIPRO_SHELL_DETACHED_MARK:-}" ]; then : > "$HAIPRO_SHELL_DETACHED_MARK"; fi
  RECORD_REFUSALS=1
  lock_acquire
  [ -f "$UDIR/golden.json" ] || reject NO_GOLDEN "run golden first"
  recover_unit 1
  _cut_gsha=$(golden_sha)
  [ "$(sha_of "$(golden_apk)")" = "$_cut_gsha" ] || fail GOLDEN_CORRUPT "$(golden_apk)"
  _cut_st="$UDIR/stage/$(apk_name)"
  CAND_SHA=$(cat "$_cut_st.sha256" 2>/dev/null)
  is_sha "$CAND_SHA" || reject NO_STAGE "stage a candidate first"
  quarantined "$CAND_SHA" && reject QUARANTINED "$CAND_SHA"
  [ "$(sha_of "$_cut_st")" = "$CAND_SHA" ] || reject STAGE_SHA_MISMATCH "$_cut_st"
  CUT_TGT=$(golden_target)
  [ -f "$CUT_TGT" ] || reject TARGET_MISSING "$CUT_TGT"
  _cut_pp=$(run_to 10000 pm path "$U_PKG" 2>/dev/null | sed -n 's/^package://p' | head -n 1 | tr -d '\r')
  [ -z "$_cut_pp" ] || [ "$_cut_pp" = "$CUT_TGT" ] || reject TARGET_MOVED "$_cut_pp != $CUT_TGT"
  CUT_CUR_SHA=$(sha_of "$CUT_TGT")
  [ "$CUT_CUR_SHA" = "$CAND_SHA" ] && reject ALREADY_ACTIVE "$CAND_SHA"
  [ -f "$(golden_cache)" ] || golden_cache_ensure # a guard upgraded over an old capture: once, before arming

  CUT_MODE=$U_RESTART
  [ "$CUT_CLASS" = manifest ] && CUT_MODE=soft
  T_ARM=$(now_ms); T_SWAPPED=""; T_KILL0=""; T_NEWPID0=""; T_PROBE0=""; T_RECOVERED=""
  PID_ORIG=$(pid_of_unit)
  PID_AFTER_CUT=""
  CUT_ARMED=$(wall_ms)
  _pending() { # phase
    printf '{"unit":"%s","id":"%s","target":"%s","stagedSha":"%s","prevSha":"%s","class":"%s","armedAtMs":%s,"deadlineMs":%s,"pusher":"%s","guardPid":%s,"phase":"%s"}' \
      "$U" "$CUT_ID" "$CUT_TGT" "$CAND_SHA" "$CUT_CUR_SHA" "$CUT_CLASS" "$CUT_ARMED" \
      "$((START_MS + U_COMMIT_MS))" "$PUSHER" "$$" "$1"
  }
  # 1. arm the guard before touching anything
  write_atomic "$UDIR/pending.json" "$(_pending armed)" || fail WRITE_FAILED pending.json
  log "cut $CUT_ID armed $CAND_SHA class=$CUT_CLASS"
  # 2. keep the APK in service as prev (a hard link beside the target; a copy under $ROOT without links); oat/ aside
  _cut_prev="$UDIR/prev/$(apk_name)"
  mkdir -p "$UDIR/prev"
  _cut_linked=0
  if cache_link "$CUT_TGT" "$(prev_cache)"; then
    _cut_linked=1
  else
    rm -f "$(prev_cache)"
    if [ "$(sha_of "$_cut_prev")" != "$CUT_CUR_SHA" ]; then
      if ! { cp "$CUT_TGT" "$_cut_prev.tmp" && sync_fs "$ROOT" && mv -f "$_cut_prev.tmp" "$_cut_prev"; }; then fail COPY_FAILED prev; fi
    fi
  fi
  write_atomic "$UDIR/prev.sha" "$CUT_CUR_SHA"
  [ $_cut_linked = 1 ] && rm -f "$_cut_prev" # an older APK; the link beside the target is prev now (state.json linked.prev)
  oat_stash
  write_atomic "$UDIR/pending.json" "$(_pending prev-saved)"
  # 3 + 4. candidate beside the target, then one rename
  if ! install_file "$_cut_st" "$CAND_SHA" trusted; then
    oat_restore
    rm -f "$UDIR/pending.json"
    fail SWAP_FAILED "$CUT_TGT"
  fi
  T_SWAPPED=$(now_ms)
  write_atomic "$UDIR/pending.json" "$(_pending swapped)"
  log "swapped"
  [ "$CUT_CLASS" = res-drift ] && overlay_rebind
  # 5. restart the one process
  PID_BEFORE=$PID_ORIG
  restart_unit "$CUT_MODE"
  T_KILL0=$T_KILL
  write_atomic "$UDIR/pending.json" "$(_pending restarted)"
  # 6. watch: no-start / flap / probe / commit window
  OBS_COMMIT_MS=$U_COMMIT_MS
  if observe "$START_MS"; then
    T_NEWPID0=$T_NEWPID; T_PROBE0=$T_PROBE; PID_AFTER_CUT=$PID_AFTER
    echo "$CAND_SHA" > "$UDIR/active"
    _cut_dir=${CUT_TGT%/*}
    rm -rf "$_cut_dir/.oat.prev"
    rm -f "$UDIR/pending.json"
    sync_fs "$ROOT"
    record_result "$(result_json cut committed ok 0)"
    log "cut $CUT_ID committed"
    # Rebuild the AOT code for the new dex in the background; ART runs from the APK until then.
    (run_to 600000 cmd package compile -m speed -f "$U_PKG" >/dev/null 2>&1 &)
    cat "$UDIR/last.json"
    lock_release
    return 0
  fi
  # 7. roll back
  _cut_reason=$OBS_REASON
  T_NEWPID0=$T_NEWPID; T_PROBE0=$T_PROBE; PID_AFTER_CUT=$PID_AFTER
  log "cut $CUT_ID failed: $_cut_reason"
  failover "$CAND_SHA" "$CUT_MODE"
  rm -f "$UDIR/pending.json"
  sync_fs "$ROOT"
  record_result "$(result_json cut "$OUTCOME" "$_cut_reason" "$EXIT")"
  cat "$UDIR/last.json"
  lock_release
  return "$EXIT"
}

cmd_rollback() { # [prev|golden]
  _rb_to=${1:-prev}
  case "$_rb_to" in prev | golden) ;; *) reject BAD_ARGS "rollback to $_rb_to" ;; esac
  trap '' HUP INT PIPE
  lock_acquire
  [ -f "$UDIR/golden.json" ] || reject NO_GOLDEN "nothing to roll back to"
  recover_unit 1
  CUT_ID="r$(date +%s)-$$"
  CUT_CLASS=""
  CAND_SHA=$(sha_of "$(golden_target)")
  PID_ORIG=$(pid_of_unit)
  T_ARM=$(now_ms); T_SWAPPED=$T_ARM; T_KILL0=""; T_NEWPID0=""; T_PROBE0=""
  _rb_prev=$(cat "$UDIR/prev.sha" 2>/dev/null)
  _rb_src=""
  if [ "$_rb_to" = prev ]; then
    [ -n "$_rb_prev" ] && _rb_src=$(prev_src "$_rb_prev")
    [ -n "$_rb_src" ] || _rb_to=golden
  fi
  if [ "$_rb_to" = prev ]; then
    [ "$CAND_SHA" = "$_rb_prev" ] && { printf '{"ok":true,"unit":"%s","outcome":"noop","active":"%s"}\n' "$U" "$_rb_prev"; lock_release; return 0; }
    if try_rung "$_rb_src" "$_rb_prev" "$U_RESTART" prev; then
      echo "$_rb_prev" > "$UDIR/active"
      OUTCOME=rolled_back_prev; EXIT=10
    else
      golden_or_soft "$U_RESTART"
    fi
  else
    [ "$CAND_SHA" = "$(golden_sha)" ] && { printf '{"ok":true,"unit":"%s","outcome":"noop","active":"golden"}\n' "$U"; lock_release; return 0; }
    golden_or_soft "$U_RESTART"
  fi
  T_RECOVERED=$T_PROBE; PID_AFTER_CUT=$PID_AFTER
  record_result "$(result_json rollback "$OUTCOME" manual "$EXIT")"
  cat "$UDIR/last.json"
  lock_release
  return "$EXIT"
}

cmd_status() { # [unit] [--id ID]
  _id=""
  _u=""
  while [ $# -gt 0 ]; do
    case "$1" in
      --id) _id=$2; shift ;;
      *) _u=$1 ;;
    esac
    shift
  done
  _boots=$(cat "$ROOT/boot-attempts" 2>/dev/null)
  if [ -n "$_u" ]; then
    unit_load "$_u" || reject UNKNOWN_UNIT "$_u"
    if [ -n "$_id" ]; then
      is_token "$_id" || reject BAD_ARGS id
      if [ -f "$UDIR/results/$_id.json" ]; then
        printf '{"ok":true,"done":true,"result":%s}\n' "$(cat "$UDIR/results/$_id.json")"
      else
        _pid=$(json_get "$UDIR/pending.json" id)
        _gp=$(json_get "$UDIR/pending.json" guardPid)
        _orphan=false
        [ -f "$UDIR/pending.json" ] && ! alive "$_gp" && _orphan=true
        printf '{"ok":true,"done":false,"id":"%s","pendingId":"%s","phase":"%s","orphan":%s}\n' \
          "$_id" "$_pid" "$(json_get "$UDIR/pending.json" phase)" "$_orphan"
      fi
      return 0
    fi
    _pend=$(cat "$UDIR/pending.json" 2>/dev/null)
    _gp=$(json_get "$UDIR/pending.json" guardPid)
    _orphan=false
    [ -n "$_pend" ] && ! alive "$_gp" && _orphan=true
    printf '{"ok":true,"guard":%s,"bootAttempts":%s,"unit":%s,"pending":%s,"orphan":%s}\n' \
      "$GUARD_VERSION" "${_boots:-0}" "$(unit_state_json)" "${_pend:-null}" "$_orphan"
    return 0
  fi
  printf '{"ok":true,"guard":%s,"bootAttempts":%s,"evolveCleanRequested":%s,"units":{' "$GUARD_VERSION" "${_boots:-0}" \
    "$([ -f "$ROOT/evolve-clean-requested" ] && echo true || echo false)"
  _sep=""
  for _uu in $UNITS; do
    unit_load "$_uu"
    _pend=$(cat "$UDIR/pending.json" 2>/dev/null)
    printf '%s"%s":{"state":%s,"pending":%s}' "$_sep" "$_uu" "$(unit_state_json)" "${_pend:-null}"
    _sep=","
  done
  printf '}}\n'
}

cmd_recover() { # [unit]
  trap '' HUP INT PIPE
  lock_acquire
  if [ -n "${1:-}" ]; then
    unit_load "$1" || reject UNKNOWN_UNIT "$1"
    recover_unit 1
  else
    recover_all_live
  fi
  printf '{"ok":true,"recovered":true}\n'
  lock_release
}

# post-fs-data: no guard can be running and zygote is not up. Must never block boot.
cmd_boot() {
  mkdir -p "$ROOT" || exit 1
  rm -rf "$LOCK" "$LOCK.steal"
  lock_acquire
  for _boot_u in $UNITS; do
    unit_load "$_boot_u"
    [ -f "$UDIR/golden.json" ] || continue
    recover_unit 0
  done
  _boot_n=$(cat "$ROOT/boot-attempts" 2>/dev/null)
  case "$_boot_n" in '' | *[!0-9]*) _boot_n=0 ;; esac
  _boot_n=$((_boot_n + 1))
  write_atomic "$ROOT/boot-attempts" "$_boot_n"
  if [ "$_boot_n" -ge 3 ]; then
    for _boot_u in $UNITS; do
      unit_load "$_boot_u"
      [ -f "$UDIR/golden.json" ] || continue
      [ "$(sha_of "$(golden_target)")" = "$(golden_sha)" ] && continue
      CUT_ID="b$(date +%s)-$_boot_u"; CUT_CLASS=""; CAND_SHA=$(sha_of "$(golden_target)")
      T_ARM=""; T_SWAPPED=""; T_KILL0=""; T_NEWPID0=""; T_PROBE0=""; T_RECOVERED=""
      install_file "$(golden_src)" "$(golden_sha)" trusted
      oat_drop
      echo golden > "$UDIR/active"
      record_result "$(result_json boot rolled_back_golden boot-loop 11)"
      log "boot: $_boot_n attempts, back to golden"
    done
    : > "$ROOT/evolve-clean-requested"
    sync_fs "$ROOT"
  fi
  lock_release
  return 0
}

cmd_boot_ok() {
  mkdir -p "$ROOT" || exit 1
  write_atomic "$ROOT/boot-attempts" 0
}

# ---------------------------------------------------------------- main

main() {
  clock_raw
  CLOCK_T0=$CLOCK_S
  _cmd=${1:-}
  [ $# -gt 0 ] && shift
  case "$_cmd" in
    golden | stage | cut | rollback)
      unit_load "${1:-}" || reject UNKNOWN_UNIT "${1:-}"
      shift
      case "$_cmd" in
        golden) cmd_golden ;;
        stage) cmd_stage "$@" ;;
        cut) cmd_cut "$@" ;;
        rollback) cmd_rollback "$@" ;;
      esac
      ;;
    status) cmd_status "$@" ;;
    recover) cmd_recover "$@" ;;
    boot) cmd_boot ;;
    boot-ok) cmd_boot_ok ;;
    version) printf '{"ok":true,"guard":%s}\n' "$GUARD_VERSION" ;;
    *) reject BAD_ARGS "usage: golden|stage|cut|status|rollback|recover|boot|boot-ok UNIT ..." ;;
  esac
}

main "$@"
