#!/usr/bin/env bash
# Walks everything a reply can draw against the pretend server, headless, with a picture of each:
#   scripts/shots-rich.sh <folder with the built binaries> <output folder>
# Dark and light, at 1024 and 420 wide in Broadway and at 1600 in a headless Weston.
set -euo pipefail
BIN=${1:?folder with hearth and hearth-fakehost}
OUT=${2:?output folder}
DISPLAY_NO=${HEARTH_SHOTS_DISPLAY:-47}
PORT=${HEARTH_SHOTS_PORT:-18791}
mkdir -p "$OUT"
OUT=$(cd "$OUT" && pwd)
export XDG_CONFIG_HOME="$OUT/.config-rich" XDG_CACHE_HOME="$OUT/.cache" XDG_RUNTIME_DIR="$OUT/.run-rich"
# On no session bus: there this app would hand over to one that already runs.
export DBUS_SESSION_BUS_ADDRESS="unix:path=$OUT/.run-rich/none"
mkdir -p "$XDG_RUNTIME_DIR" && chmod 700 "$XDG_RUNTIME_DIR"
PIDS=()
trap 'kill "${PIDS[@]}" 2>/dev/null || true' EXIT
gtk4-broadwayd --address 127.0.0.1 ":$DISPLAY_NO" >/dev/null 2>&1 &
PIDS+=($!)
sizes="wide:1024x720 narrow:420x760"
if command -v weston >/dev/null 2>&1; then
  weston --backend=headless --width=1600 --height=900 --socket=hearth-rich --idle-time=0 >/dev/null 2>&1 &
  PIDS+=($!)
  sizes="$sizes xwide:1600x900"
fi
sleep 2
status=0
for size in ${HEARTH_RICH_SIZES:-$sizes}; do
  for theme in ${HEARTH_RICH_THEMES:-dark light}; do
    name="rich-$theme-${size%%:*}"
    HEARTH_FAKE_RICH=1 "$BIN/hearth-fakehost" "$PORT" 5 >/dev/null 2>&1 &
    HOST=$!
    PIDS+=("$HOST")
    sleep 0.5
    mkdir -p "$OUT/$name"
    screen=(GDK_BACKEND=broadway BROADWAY_DISPLAY=":$DISPLAY_NO")
    [ "${size%%:*}" = xwide ] && screen=(GDK_BACKEND=wayland WAYLAND_DISPLAY=hearth-rich)
    if ! env "${screen[@]}" GSK_RENDERER=cairo HEARTH_WALK=rich HEARTH_SHOTS="$OUT/$name" HEARTH_THEME="$theme" HEARTH_WINDOW="${size##*:}" \
      HEARTH_DEV_SERVER="http://127.0.0.1:$PORT" HEARTH_DEV_TOKEN=fake-token-for-tests timeout 420 "$BIN/hearth"; then
      echo "walk failed: $name"
      status=1
    fi
    kill "$HOST" 2>/dev/null || true
    wait "$HOST" 2>/dev/null || true
  done
done
exit $status
