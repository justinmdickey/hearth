#!/bin/bash
# The desktop's half of the privacy check (the phone's is RepoHygieneTest.kt): this repository is
# public, so no private address, machine name, key or personal path belongs in it.
#   scripts/privacy.sh [folder]     another folder than linux/, for checking this check
set -uo pipefail
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
LINUX=${1:-$ROOT/linux}
WORKFLOWS=("$ROOT/.github/workflows/linux.yml" "$ROOT/.github/workflows/linux-release.yml")
bad=0
none() { # what it is, the pattern, where
  local what=$1 pattern=$2 found
  shift 2
  found=$(grep -rInP --exclude-dir=target --exclude=Cargo.lock --exclude=privacy.sh -e "$pattern" -- "$@")
  if [ -n "$found" ]; then
    echo "$what:"
    echo "$found" | cut -c1-200
    bad=1
  fi
}
# Private ranges and the tailnet's; 127.0.0.1 is this machine.
none "a private address" '\b(192\.168|10\.\d+|172\.(1[6-9]|2\d|3[01]))\.\d+\.\d+|\b100\.(6[4-9]|[7-9]\d|1[01]\d|12[0-7])\.\d+\.\d+' "$LINUX" "${WORKFLOWS[@]}"
none "a tailnet name" '\b[\w-]+\.ts\.net\b' "$LINUX" "${WORKFLOWS[@]}"
none "key material" 'BEGIN [A-Z ]*PRIVATE KEY' "$LINUX" "${WORKFLOWS[@]}"
none "somebody's home folder" '/(home|Users)/(?!you\b|user\b|someone\b)\w+|/root/' "$LINUX" "${WORKFLOWS[@]}"
none "an e-mail address" '\b[\w.+-]+@(?!users\.noreply\.github\.com|example\.)[\w-]+(\.[\w-]+)*\.(com|net|org|dev|io|me)\b' "$LINUX" "${WORKFLOWS[@]}"
none "an action that is not pinned to a commit" 'uses:\s*+(?!\S+@[0-9a-f]{40}(\s|$))' "${WORKFLOWS[@]}"
none "a workflow that prints its commands" 'set -\w*x' "${WORKFLOWS[@]}"
none "a secret where branches are built" 'secrets\.' "$ROOT/.github/workflows/linux.yml"
[ "$bad" = 0 ] && echo "nothing private in linux/"
exit $bad
