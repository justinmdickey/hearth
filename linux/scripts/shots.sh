#!/usr/bin/env bash
# Walks the app against the pretend server, headless, and saves a picture of every step:
#   scripts/shots.sh <folder with the built binaries> <output folder> [walk]
#   scripts/shots.sh --list      the names of the walks, which CI runs beside each other
# Without a name it does all of them, one after the other. No window appears anywhere: they draw
# into a headless Weston. Fails if a check fails, or if a walk ends without having got to its end.
set -euo pipefail
WALKS="dark-wide dark-narrow dark-xwide light-wide light-narrow light-xwide sizes-wide sizes-narrow first rich-dark rich-light pieces acts chats pages long-chat"
if [ "${1:-}" = --list ]; then
  tr ' ' '\n' <<<"$WALKS"
  exit
fi
BIN=${1:?folder with hearth and hearth-fakehost}
OUT=${2:?output folder}
ONLY=${3:-}
case " $WALKS " in
  *" ${ONLY:-${WALKS%% *}} "*) ;;
  *) echo "no walk is named $ONLY; there are: $WALKS"; exit 2 ;;
esac
command -v weston >/dev/null || { echo "the walks need weston"; exit 1; }
PORT=${HEARTH_SHOTS_PORT:-18791}
HERE=$(cd "$(dirname "$0")" && pwd)
mkdir -p "$OUT"
OUT=$(cd "$OUT" && pwd)
export XDG_RUNTIME_DIR="$OUT/.run"
# On no session bus: there this app would hand over to one that already runs.
export DBUS_SESSION_BUS_ADDRESS="unix:path=$OUT/.run/none"
mkdir -p "$XDG_RUNTIME_DIR" && chmod 700 "$XDG_RUNTIME_DIR"
HOST=
WESTON=
SEAT=
trap 'kill $HOST $WESTON $SEAT 2>/dev/null || true' EXIT
weston --backend=headless --width=1600 --height=900 --socket=hearth-shots --idle-time=0 >/dev/null 2>&1 &
WESTON=$!
for _ in $(seq 50); do [ -S "$XDG_RUNTIME_DIR/hearth-shots" ] && break; sleep 0.2; done
[ -S "$XDG_RUNTIME_DIR/hearth-shots" ] || { echo "weston did not start"; exit 1; }
status=0

# A pretend server of its own: host <milliseconds between words> [VAR=value]
host() {
  [ -n "$HOST" ] && { kill "$HOST" 2>/dev/null || true; wait "$HOST" 2>/dev/null || true; }
  env "${@:2}" "$BIN/hearth-fakehost" "$PORT" "$1" >/dev/null 2>&1 &
  HOST=$!
  sleep 0.5
}

# One start of the app: app <folder> <theme> <width>x<height> <seconds it may take> [what goes before the app, and VAR=value]
app() {
  local out="$OUT/$1" state="$OUT/.state/$1" from=$SECONDS good=1
  mkdir -p "$out" "$state"
  XDG_CONFIG_HOME="$state/config" XDG_CACHE_HOME="$state/cache" GDK_BACKEND=wayland WAYLAND_DISPLAY=hearth-shots GSK_RENDERER=cairo \
    HEARTH_SHOTS="$out" HEARTH_THEME="$2" HEARTH_WINDOW="$3" HEARTH_DEV_SERVER="http://127.0.0.1:$PORT" HEARTH_DEV_TOKEN=fake-token-for-tests \
    timeout "$4" "${@:5}" "$BIN/hearth" 2>&1 | tee "$state/log" || good=
  # An app that just goes away has not passed.
  grep -qE '^(walk (done|ok)|the walk is done)' "$state/log" || good=
  # Sizes that GTK cannot use: something is drawn wrong, or will be.
  ! grep -E 'reported min|reported baselines|adjusted size|Trying to measure' "$state/log" || good=
  [ -n "$good" ] || status=1
  echo "$([ -n "$good" ] && echo "walk passed" || echo "walk failed"): $1 in $((SECONDS - from)) s"
  [ -n "$good" ]
}

size_of() {
  case $1 in wide) echo 1024x720 ;; narrow) echo 420x760 ;; xwide) echo 1600x900 ;; esac
}

run() {
  local theme what size
  case $1 in
    # The whole app. The pretend releases are signed with a made-up key.
    dark-* | light-*)
      host 150
      app "$1" "${1%-*}" "$(size_of "${1#*-}")" 900 env HEARTH_DEV_RELEASES="http://127.0.0.1:$PORT" HEARTH_DEV_RELEASES_KEY="$("$BIN/hearth-fakehost" key)" || true
      ;;
    # The app as it is installed: no pretend settings, a clean profile and a keyring of its own, which
    # the second start reads the token from. Then a system without a keyring.
    first)
      host 5
      # What an earlier run of this walk left: the profile is to be clean.
      for old in first-start first-no-keyring keyring; do [ ! -d "$OUT/.state/$old" ] || rm -r "${OUT:?}/.state/$old"; done
      mkdir -p "$OUT/.state/keyring"
      # Root in a container has some capabilities but not all, and the keyring gives up when it cannot
      # change them. It starts with none there; anybody else has none anyway.
      local bare=""
      [ "$(id -u)" != 0 ] || bare="setpriv --inh-caps=-all --ambient-caps=-all --bounding-set=-all"
      for what in first first-again; do
        app first-start dark 1024x720 120 dbus-run-session -- env -u HEARTH_DEV_SERVER -u HEARTH_DEV_TOKEN XDG_DATA_HOME="$OUT/.state/keyring" \
          HEARTH_WALK=$what HEARTH_FIRST_SERVER="http://127.0.0.1:$PORT" HEARTH_FIRST_TOKEN=fake-token-for-tests \
          BARE="$bare" sh -c 'printf walk | $BARE gnome-keyring-daemon --unlock --components=secrets >/dev/null || echo "the keyring did not start"; exec "$@"' sh || break
      done
      app first-no-keyring light 420x760 120 env -u HEARTH_DEV_SERVER -u HEARTH_DEV_TOKEN \
        HEARTH_WALK=first-no-keyring HEARTH_FIRST_SERVER="http://127.0.0.1:$PORT" HEARTH_FIRST_TOKEN=fake-token-for-tests || true
      ;;
    # The sizes of the interface, 80 to 200%. The settings say 150%: it has to start with that.
    sizes-*)
      mkdir -p "$OUT/.state/$1/config/hearth"
      printf '{"size":150}' >"$OUT/.state/$1/config/hearth/config.json"
      host 10
      if [ "$1" = sizes-wide ]; then app "$1" dark 1600x900 900 env HEARTH_WALK=sizes || true; else app "$1" light 420x760 900 env HEARTH_WALK=sizes || true; fi
      ;;
    # Everything a reply can draw; then a second start, to see that what was answered still is.
    rich-*)
      theme=${1#*-}
      for size in ${HEARTH_RICH_SIZES:-wide narrow xwide}; do
        host 5 HEARTH_FAKE_RICH=1
        what="rich-$theme-$size"
        app "$what" "$theme" "$(size_of "$size")" 420 env HEARTH_WALK=rich || continue
        app "$what" "$theme" "$(size_of "$size")" 240 env HEARTH_WALK=rich-again || continue
        # How an answer arrives.
        [ "$what" != rich-dark-wide ] || app "$what" "$theme" "$(size_of "$size")" 420 env HEARTH_WALK=stream || true
      done
      ;;
    # The newer parts of a layout: values that are set, drawings, lanes, marks, timers. As wide as a
    # phone in both themes, at 130%, and in a wide window.
    pieces)
      for what in "dark 420x760 110" "light 420x760 110" "large 420x760 130" "wide 1024x720 110"; do
        set -- $what
        mkdir -p "$OUT/.state/pieces-$1/config/hearth"
        printf '{"size":%s}' "$3" >"$OUT/.state/pieces-$1/config/hearth/config.json"
        host 5 HEARTH_FAKE_PIECES=1
        app "pieces-$1" "$([ "$1" = light ] && echo light || echo dark)" "$2" 240 env HEARTH_WALK=pieces || true
      done
      ;;
    # Replies that are answered in place, and a second start that finds what was done.
    acts)
      for what in "dark 420x760 110" "light 420x760 110" "large 420x760 130" "wide 1024x720 110"; do
        set -- $what
        mkdir -p "$OUT/.state/acts-$1/config/hearth"
        printf '{"size":%s}' "$3" >"$OUT/.state/acts-$1/config/hearth/config.json"
        host 5 HEARTH_FAKE_ACTS=1
        theme=$([ "$1" = light ] && echo light || echo dark)
        app "acts-$1" "$theme" "$2" 240 env HEARTH_WALK=acts || continue
        app "acts-$1" "$theme" "$2" 120 env HEARTH_WALK=acts-again || true
      done
      ;;
    # Files on a message, a message changed and tried again, the connectors of a profile, dictation, read aloud,
    # the commands, how full a chat is, the way back to the end. Each
    # with a server of its own: they change the chat.
    chats)
      for what in ${HEARTH_CHATS:-attach again connectors dictate aloud commands usage latest long find layout handoff own mend profiles listed queue live cards livechat}; do
        local fake=(HEARTH_FAKE_PARTS="$([[ "$what" != handoff && "$what" != find ]] || echo 1)" HEARTH_FAKE_FIND="$([ "$what" != find ] || echo 120)" HEARTH_FAKE_OWN="$([ "$what" != own ] || echo 1)" HEARTH_FAKE_LIVE="$([[ "$what" != live && "$what" != cards && "$what" != livechat ]] || echo 1)" HEARTH_FAKE_OFF="$([ "$what" != mend ] || echo ember-large)" HEARTH_FAKE_MIXED="$([ "$what" != long ] || echo 500)")
        # The messages of "queue" wait behind an answer that must still be going on at the end.
        local pace=$([ "$what" != queue ] && echo 5 || echo 60)
        host "$pace" "${fake[@]}"
        app "$what-dark-1280x800" dark 1280x800 240 env HEARTH_WALK=$what || true
        host "$pace" "${fake[@]}"
        app "$what-light-420x760" light 420x760 240 env HEARTH_WALK=$what || true
      done
      # Tab and the arrow keys want an active window, and that a display with a seat.
      weston --backend=headless --fake-seat --width=1600 --height=900 --socket=hearth-seat --idle-time=0 >/dev/null 2>&1 &
      SEAT=$!
      for _ in $(seq 50); do [ -S "$XDG_RUNTIME_DIR/hearth-seat" ] && break; sleep 0.2; done
      host 5
      for size in 1280x800 420x760; do
        app "tab-dark-$size" dark "$size" 60 env WAYLAND_DISPLAY=hearth-seat HEARTH_WALK=tab || true
      done
      ;;
    # Pages the assistant wrote, with the web engine and its sandbox, which want a session bus: one
    # of their own. With the sandbox switched off no page may be drawn. "side" is the panel at the
    # right: beside the chat, over it, and as the whole window.
    pages)
      host 5
      for size in "pages dark 1024x720" "pages light 1024x720" "pages-unsafe dark 1024x720" \
        "side dark 1280x800" "side light 1024x720" "side dark 1600x900" "side dark 420x760"; do
        read -r what theme size <<<"$size"
        app "$what-$theme-$size" "$theme" "$size" 240 dbus-run-session -- env HEARTH_WALK="$what" \
          WEBKIT_DISABLE_SANDBOX_THIS_IS_DANGEROUS="$([ "$what" = pages-unsafe ] && echo 1 || echo 0)" || true
      done
      ;;
    # A chat of 600 stored messages and a long answer: it opens in a window of rows and keeps its
    # place when earlier rows come. The times are for reading, not a gate.
    long-chat)
      # Links to older chats land on a message far up in it, and beside it when there is room.
      for size in "dark 1280x800" "light 420x760"; do
        read -r theme what <<<"$size"
        host 5 HEARTH_FAKE_LONG=300
        app "links-$theme-$what" "$theme" "$what" 240 env HEARTH_WALK=links || true
      done
      mkdir -p "$OUT/long-chat"
      "$HERE/bench.sh" "$BIN" 600 2>&1 | tee "$OUT/long-chat/times.txt" || status=1
      ;;
  esac
}

for w in ${ONLY:-$WALKS}; do
  echo "== $w"
  run "$w"
done
exit $status
