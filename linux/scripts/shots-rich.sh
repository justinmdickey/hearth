#!/usr/bin/env bash
# Walks everything a reply can draw against the pretend server, headless, with a picture of each:
#   scripts/shots-rich.sh <folder with the built binaries> <output folder>
# Dark and light, at 1024, 420 and 1600 wide, in a headless Weston (without it: Broadway, not 1600).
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
sizes="wide:1024x720 narrow:420x760"
if command -v weston >/dev/null 2>&1; then
  # A real compositor draws many times faster than Broadway without a browser.
  weston --backend=headless --width=1600 --height=900 --socket=hearth-rich --idle-time=0 >/dev/null 2>&1 &
  screen=(GDK_BACKEND=wayland WAYLAND_DISPLAY=hearth-rich)
  sizes="$sizes xwide:1600x900"
else
  gtk4-broadwayd --address 127.0.0.1 ":$DISPLAY_NO" >/dev/null 2>&1 &
  screen=(GDK_BACKEND=broadway BROADWAY_DISPLAY=":$DISPLAY_NO")
fi
PIDS+=($!)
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
    # Then a second start, to see that what was answered still is.
    walks="rich rich-again"
    # How an answer arrives needs frames, which only a real compositor gives.
    [ "$name" = rich-dark-wide ] && [ "${screen[0]}" = GDK_BACKEND=wayland ] && walks="$walks stream"
    for walk in $walks; do
      if ! env "${screen[@]}" GSK_RENDERER=cairo HEARTH_WALK=$walk HEARTH_SHOTS="$OUT/$name" HEARTH_THEME="$theme" HEARTH_WINDOW="${size##*:}" \
        HEARTH_DEV_SERVER="http://127.0.0.1:$PORT" HEARTH_DEV_TOKEN=fake-token-for-tests timeout 420 "$BIN/hearth"; then
        echo "walk failed: $name $walk"
        status=1
        break
      fi
    done
    kill "$HOST" 2>/dev/null || true
    wait "$HOST" 2>/dev/null || true
  done
done
# Files on a message; then a message changed and tried again, and questions on the side. Each
# with a server of its own (and the connectors of a profile): they change the chat.
if [ "${screen[0]}" = GDK_BACKEND=wayland ]; then
  for walk in "attach dark 1280x800" "attach light 420x760" "again dark 1280x800" "again light 420x760" \
    "connectors dark 1280x800" "connectors light 420x760"; do
    read -r what theme size <<<"$walk"
    "$BIN/hearth-fakehost" "$PORT" 5 >/dev/null 2>&1 &
    HOST=$!
    PIDS+=("$HOST")
    sleep 0.5
    out="$OUT/$what-$theme-$size"
    mkdir -p "$out"
    if ! env "${screen[@]}" GSK_RENDERER=cairo HEARTH_WALK="$what" HEARTH_SHOTS="$out" HEARTH_THEME="$theme" HEARTH_WINDOW="$size" \
      HEARTH_DEV_SERVER="http://127.0.0.1:$PORT" HEARTH_DEV_TOKEN=fake-token-for-tests timeout 240 "$BIN/hearth"; then
      echo "walk failed: $walk"
      status=1
    fi
    kill "$HOST" 2>/dev/null || true
    wait "$HOST" 2>/dev/null || true
  done
fi
# Pages the assistant wrote, with the web engine and its sandbox, which want a session bus: one of
# their own. The second is the same app with the sandbox switched off: it must not draw a page.
if [ "${screen[0]}" = GDK_BACKEND=wayland ]; then
  "$BIN/hearth-fakehost" "$PORT" 5 >/dev/null 2>&1 &
  PIDS+=("$!")
  sleep 0.5
  # "side" is the panel at the right: beside the chat, over it, and as the whole window.
  for walk in "pages dark 1024x720" "pages light 1024x720" "pages-unsafe dark 1024x720" \
    "side dark 1280x800" "side light 1024x720" "side dark 1600x900" "side dark 420x760"; do
    read -r what theme size <<<"$walk"
    out="$OUT/rich-$theme-pages"
    [ "$what" = side ] && out="$OUT/side-$theme-$size"
    [ "$what" = pages-unsafe ] && unsafe=1 || unsafe=0
    mkdir -p "$out"
    if ! dbus-run-session -- env "${screen[@]}" GSK_RENDERER=cairo WEBKIT_DISABLE_SANDBOX_THIS_IS_DANGEROUS=$unsafe HEARTH_WALK="$what" \
      HEARTH_SHOTS="$out" HEARTH_THEME="$theme" HEARTH_WINDOW="$size" \
      HEARTH_DEV_SERVER="http://127.0.0.1:$PORT" HEARTH_DEV_TOKEN=fake-token-for-tests timeout 240 "$BIN/hearth"; then
      echo "walk failed: $walk"
      status=1
    fi
  done
fi
exit $status
