#!/usr/bin/env bash
# Run Gradle in a shared android-ci image. One build at a time (flock), 4 workers. Override the lock path with HEARTH_BUILD_LOCK.
#   scripts/gradle.sh testDebugUnitTest      scripts/gradle.sh assembleDebug assembleRelease
set -euo pipefail
REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
IMAGE="${CI_IMAGE:-android-ci:907b1bcd7c5c}"        # has platform 37.1 + build-tools 37.0.0
VOLUME="${VOLUME:-hearth-gradle-home}"
docker volume inspect "$VOLUME" >/dev/null 2>&1 || { docker volume create "$VOLUME" >/dev/null
  docker run --rm -v "$VOLUME":/h --user 0:0 "$IMAGE" chown 1000:1000 /h; }
# Release signing: if the keystore dir exists (outside the repo, never committed) the release build is signed. Passwords reach the
# container only through --env-file, never on the command line or in the log.
SIGN_DIR="${HEARTH_SIGN_DIR:-$HOME/.config/hearth-release}"
SIGN=()
if [ -f "$SIGN_DIR/hearth-release.jks" ] && [ -f "$SIGN_DIR/signing.env" ]; then
  SIGN=(-v "$SIGN_DIR":/sign:ro --env-file "$SIGN_DIR/signing.env" -e ANDROID_KEYSTORE_FILE=/sign/hearth-release.jks)
fi
# HEARTH_JAVA_HOME=/home/builder/jdk17 runs the build on that JDK (CI uses 17; JDK 21 hides Java 21-only calls such as List.removeLast).
JAVA=(); [ -n "${HEARTH_JAVA_HOME:-}" ] && JAVA=(-e "JAVA_HOME=$HEARTH_JAVA_HOME")
exec flock "${HEARTH_BUILD_LOCK:-/tmp/android-build.lock}" docker run --rm --name hearth-gradle --memory="${HEARTH_GRADLE_MEM:-8g}" --cpus=6 --user "$(id -u):$(id -g)" "${SIGN[@]}" "${JAVA[@]}" \
  -e HOME=/home/builder -v "$VOLUME":/home/builder -v "$REPO":/work -w /work "$IMAGE" \
  ./gradlew --max-workers=4 -Dorg.gradle.jvmargs='-Xmx3g -XX:MaxMetaspaceSize=768m' --stacktrace "$@"
