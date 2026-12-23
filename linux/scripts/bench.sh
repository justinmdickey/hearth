#!/usr/bin/env bash
# Measures the window on a long chat, headless, against the pretend server:
#   scripts/bench.sh <folder with the built binaries> [stored messages, default 2000]
# Prints how long a chat of that many messages takes to open and how the page keeps up while a
# long answer streams in. No window appears anywhere (GTK draws into Broadway on this machine).
set -euo pipefail
BIN=${1:?folder with hearth and hearth-fakehost}
N=${2:-2000}
DISPLAY_NO=${HEARTH_SHOTS_DISPLAY:-48}
PORT=${HEARTH_SHOTS_PORT:-18792}
TMP=$(mktemp -d "${TMPDIR:-/tmp}/hearth-bench.XXXXXX")
export XDG_CONFIG_HOME="$TMP/config" XDG_CACHE_HOME="$TMP/cache"
gtk4-broadwayd --address 127.0.0.1 ":$DISPLAY_NO" >/dev/null 2>&1 &
BROADWAY=$!
HEARTH_FAKE_LONG=$N "$BIN/hearth-fakehost" "$PORT" 2 >/dev/null 2>&1 &
HOST=$!
cleanup() {
  kill "$HOST" "$BROADWAY" 2>/dev/null || true
  rm -r "$TMP" 2>/dev/null || true
}
trap cleanup EXIT
sleep 1
GDK_BACKEND=broadway BROADWAY_DISPLAY=":$DISPLAY_NO" GSK_RENDERER=cairo \
  HEARTH_BENCH=1 HEARTH_THEME=dark HEARTH_WINDOW=1024x720 \
  HEARTH_DEV_SERVER="http://127.0.0.1:$PORT" HEARTH_DEV_TOKEN=fake-token-for-tests \
  timeout 600 "$BIN/hearth" >"$TMP/out" 2>&1 || true
grep "^bench\|check failed" "$TMP/out" || true
# A long chat that does not open in a window of rows, or loses its place when earlier rows
# come, fails this; the numbers themselves are only printed.
if grep -q "check failed" "$TMP/out" || ! grep -q "^bench stream" "$TMP/out"; then
  echo "bench failed"
  exit 1
fi
