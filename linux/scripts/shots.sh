#!/usr/bin/env bash
# Walks the app against the pretend server, headless, and saves a picture of every step:
#   scripts/shots.sh <folder with the built binaries> <output folder>
# Four runs: dark and light, wide (1024x720) and narrow (420x760). No window appears anywhere:
# GTK draws into its Broadway backend, bound to this machine only. Fails if a check in the walk fails.
set -euo pipefail
BIN=${1:?folder with hearth and hearth-fakehost}
OUT=${2:?output folder}
DISPLAY_NO=${HEARTH_SHOTS_DISPLAY:-47}
PORT=${HEARTH_SHOTS_PORT:-18791}

mkdir -p "$OUT"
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
      HEARTH_DEV_SERVER="http://127.0.0.1:$PORT" HEARTH_DEV_TOKEN=fake-token-for-tests \
      timeout 180 "$BIN/hearth"; then
      echo "walk failed: $theme $name"
      status=1
    fi
    kill "$HOST" 2>/dev/null || true
    wait "$HOST" 2>/dev/null || true
    HOST=
  done
done
exit $status
