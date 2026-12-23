#!/bin/bash
# Signs a built package:  HEARTH_LINUX_SIGNING_KEY="$(cat key.pem)" packaging/sign.sh <folder>/<package>
# Writes <package>.sha256 (one line, as sha256sum writes it) and <package>.sha256.sig, the
# Ed25519 signature of that line. The key is never printed and is on disk only while openssl reads it.
#   packaging/sign.sh --check   only sees that the key is there and belongs to the app's public key
set -euo pipefail
WHAT=${1:?a package, or --check}
KEY_FILE=$(dirname "$0")/../installer/src/key.rs
[ -n "${HEARTH_LINUX_SIGNING_KEY:-}" ] || { echo "::error::HEARTH_LINUX_SIGNING_KEY is not set: a package without a signature is never offered to anyone. See linux/packaging/README.md."; exit 1; }

DIR=$(mktemp -d)
trap 'rm -r "$DIR"' EXIT
(umask 077 && printf '%s\n' "$HEARTH_LINUX_SIGNING_KEY" > "$DIR/key.pem")
openssl pkey -in "$DIR/key.pem" -pubout -out "$DIR/pub.pem" 2>/dev/null || { echo "::error::HEARTH_LINUX_SIGNING_KEY is not a private key in PEM form"; exit 1; }
MINE=$(openssl pkey -pubin -in "$DIR/pub.pem" -outform DER | tail -c 32 | od -An -v -tx1 | tr -d ' \n')
BUILT_IN=${HEARTH_LINUX_PUBLIC_KEY:-$(sed -n 's/^pub const PUBLIC_KEY: &str = "\(.*\)";$/\1/p' "$KEY_FILE")}
[ -n "$BUILT_IN" ] || { echo "::error::PUBLIC_KEY in linux/installer/src/key.rs is empty: no app could check this package. See linux/packaging/README.md."; exit 1; }
[ "$MINE" = "$BUILT_IN" ] || { echo "::error::HEARTH_LINUX_SIGNING_KEY does not belong to PUBLIC_KEY in linux/installer/src/key.rs"; exit 1; }
[ "$WHAT" != --check ] || { echo "the signing key is there and is the app's"; exit 0; }

cd "$(dirname "$WHAT")"
PKG=$(basename "$WHAT")
sha256sum "$PKG" > "$PKG.sha256"
openssl pkeyutl -sign -rawin -inkey "$DIR/key.pem" -in "$PKG.sha256" -out "$PKG.sha256.sig"
openssl pkeyutl -verify -rawin -pubin -inkey "$DIR/pub.pem" -in "$PKG.sha256" -sigfile "$PKG.sha256.sig"
[ "$(stat -c %s "$PKG.sha256.sig")" = 64 ] || { echo "::error::that is not an Ed25519 signature"; exit 1; }
