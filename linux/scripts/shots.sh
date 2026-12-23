#!/usr/bin/env bash
# Walks the app against the pretend server, headless, and saves a picture of every step:
#   scripts/shots.sh <folder with the built binaries> <output folder>
# Six runs: dark and light, wide (1024x720), narrow (420x760) and, in Weston, 1600x900. Then two
# over the sizes of the interface, 80 to 200%, wide and narrow. No window appears anywhere:
# GTK draws into its Broadway backend, bound to this machine only. Fails if a check in the walk fails.
set -euo pipefail
BIN=${1:?folder with hearth and hearth-fakehost}
OUT=${2:?output folder}
DISPLAY_NO=${HEARTH_SHOTS_DISPLAY:-47}
PORT=${HEARTH_SHOTS_PORT:-18791}
# The pretend releases are signed with a made-up key.
KEY=$("$BIN/hearth-fakehost" key)

mkdir -p "$OUT"
OUT=$(cd "$OUT" && pwd)
export XDG_CONFIG_HOME="$OUT/.config" XDG_CACHE_HOME="$OUT/.cache"
gtk4-broadwayd --address 127.0.0.1 ":$DISPLAY_NO" >/dev/null 2>&1 &
BROADWAY=$!
HOST=
cleanup() {
  [ -n "$HOST" ] && kill "$HOST" 2>/dev/null || true
  kill "$BROADWAY" 2>/dev/null || true
}
trap cleanup EXIT
sleep 1

status=0
for theme in dark light; do
  for size in wide:1024x720 narrow:420x760; do
    name=${size%%:*}
    "$BIN/hearth-fakehost" "$PORT" 150 >/dev/null 2>&1 &
    HOST=$!
    sleep 0.5
    mkdir -p "$OUT/$theme-$name"
    if ! GDK_BACKEND=broadway BROADWAY_DISPLAY=":$DISPLAY_NO" GSK_RENDERER=cairo \
      HEARTH_SHOTS="$OUT/$theme-$name" HEARTH_THEME=$theme HEARTH_WINDOW=${size##*:} \
      HEARTH_DEV_SERVER="http://127.0.0.1:$PORT" HEARTH_DEV_RELEASES="http://127.0.0.1:$PORT" HEARTH_DEV_RELEASES_KEY="$KEY" HEARTH_DEV_TOKEN=fake-token-for-tests \
      timeout 420 "$BIN/hearth"; then
      echo "walk failed: $theme $name"
      status=1
    fi
    kill "$HOST" 2>/dev/null || true
    wait "$HOST" 2>/dev/null || true
    HOST=
  done
done
# A window wider than the Broadway screen (1024): the same walk at 1600x900 inside a headless
# Weston, which draws to memory only. Skipped where Weston is not installed.
if command -v weston >/dev/null 2>&1; then
  export XDG_RUNTIME_DIR="$OUT/.run"
  mkdir -p "$XDG_RUNTIME_DIR" && chmod 700 "$XDG_RUNTIME_DIR"
  weston --backend=headless --width=1600 --height=900 --socket=hearth-shots --idle-time=0 >/dev/null 2>&1 &
  WESTON=$!
  trap 'cleanup; kill "$WESTON" 2>/dev/null || true' EXIT
  sleep 2
  for theme in dark light; do
    "$BIN/hearth-fakehost" "$PORT" 150 >/dev/null 2>&1 &
    HOST=$!
    sleep 0.5
    mkdir -p "$OUT/$theme-xwide"
    if ! GDK_BACKEND=wayland WAYLAND_DISPLAY=hearth-shots GSK_RENDERER=cairo \
      HEARTH_SHOTS="$OUT/$theme-xwide" HEARTH_THEME=$theme HEARTH_WINDOW=1600x900 \
      HEARTH_DEV_SERVER="http://127.0.0.1:$PORT" HEARTH_DEV_RELEASES="http://127.0.0.1:$PORT" HEARTH_DEV_RELEASES_KEY="$KEY" HEARTH_DEV_TOKEN=fake-token-for-tests \
      timeout 420 "$BIN/hearth"; then
      echo "walk failed: $theme xwide"
      status=1
    fi
    kill "$HOST" 2>/dev/null || true
    wait "$HOST" 2>/dev/null || true
    HOST=
  done
  # The sizes of the interface. The settings file says 150%: the app has to start with that.
  for size in wide:1600x900:dark narrow:420x760:light; do
    IFS=: read -r name window theme <<<"$size"
    "$BIN/hearth-fakehost" "$PORT" 10 >/dev/null 2>&1 &
    HOST=$!
    sleep 0.5
    mkdir -p "$OUT/sizes-$name" "$OUT/.config-sizes/hearth"
    printf '{"size":150}' >"$OUT/.config-sizes/hearth/config.json"
    if ! GDK_BACKEND=wayland WAYLAND_DISPLAY=hearth-shots GSK_RENDERER=cairo XDG_CONFIG_HOME="$OUT/.config-sizes" \
      HEARTH_WALK=sizes HEARTH_SHOTS="$OUT/sizes-$name" HEARTH_THEME=$theme HEARTH_WINDOW=$window \
      HEARTH_DEV_SERVER="http://127.0.0.1:$PORT" HEARTH_DEV_TOKEN=fake-token-for-tests \
      timeout 420 "$BIN/hearth"; then
      echo "walk failed: sizes $name"
      status=1
    fi
    kill "$HOST" 2>/dev/null || true
    wait "$HOST" 2>/dev/null || true
    HOST=
  done
else
  echo "no weston: the 1600 wide walk and the walks over the sizes were skipped"
fi
# Everything a reply can draw.
"$(dirname "$0")/shots-rich.sh" "$BIN" "$OUT" || status=1
exit $status
