#!/usr/bin/env bash
# Copies the TDLib build output (Java API + native lib) into tdlib-out/,
# where Gradle picks it up. Source of truth: tdlib/td at the pinned commit
# below, built from source — no prebuilt binaries from unknown sources.
#
# Usage: scripts/prepare-tdlib.sh [path-to-tdlib-checkout]
#   The checkout must already be built:
#     cd tdlib-src/example/android
#     ./build-openssl.sh "$ANDROID_SDK_ROOT" 23.2.8568313
#     ./build-tdlib.sh "$ANDROID_SDK_ROOT" 23.2.8568313 '' '' Java 26 arm64-v8a
set -euo pipefail

TDLIB_PINNED_COMMIT="ba53e6aefe05047ca11c476bfad519c5d580e7d5" # tdlib/td master, 2026-12-10, TDLib 1.8.72
SRC="${1:-tdlib-src}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$ROOT/tdlib-out"
BUILT="$SRC/example/android/tdlib"

if [ ! -f "$BUILT/java/org/drinkless/tdlib/TdApi.java" ]; then
  echo "ERROR: $BUILT/java/.../TdApi.java not found. Build TDLib first (see header)." >&2
  exit 1
fi
if [ ! -f "$BUILT/libs/arm64-v8a/libtdjni.so" ]; then
  echo "ERROR: $BUILT/libs/arm64-v8a/libtdjni.so not found. Build TDLib first (see header)." >&2
  exit 1
fi

# Record provenance + checksums of exactly what goes into the APK.
mkdir -p "$OUT/java/org/drinkless/tdlib" "$OUT/libs/arm64-v8a" "$OUT/classes"
cp "$BUILT/java/org/drinkless/tdlib/TdApi.java" "$OUT/java/org/drinkless/tdlib/"
cp "$BUILT/java/org/drinkless/tdlib/Client.java" "$OUT/java/org/drinkless/tdlib/"
cp "$BUILT/libs/arm64-v8a/libtdjni.so" "$OUT/libs/arm64-v8a/"

# Compile the Java API into a jar so Gradle never has to compile the huge
# generated TdApi.java itself. AddIntDef annotations need androidx.annotation,
# which build-tdlib.sh downloads next to the sources.
ANNOTATION_JAR="$SRC/example/android/annotation-1.4.0.jar"
JAVAC_CP=""
[ -f "$ANNOTATION_JAR" ] && JAVAC_CP="-cp $ANNOTATION_JAR"
# shellcheck disable=SC2086
javac $JAVAC_CP -d "$OUT/classes" \
  "$OUT/java/org/drinkless/tdlib/TdApi.java" \
  "$OUT/java/org/drinkless/tdlib/Client.java"
jar cf "$OUT/tdlib.jar" -C "$OUT/classes" .
rm -rf "$OUT/classes"

{
  echo "tdlib_commit=$TDLIB_PINNED_COMMIT"
  echo "built_at=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  (cd "$OUT" && sha256sum java/org/drinkless/tdlib/TdApi.java \
      java/org/drinkless/tdlib/Client.java tdlib.jar libs/arm64-v8a/libtdjni.so)
} > "$OUT/PROVENANCE.txt"

echo "TDLib prepared in $OUT"
cat "$OUT/PROVENANCE.txt"
ls -lh "$OUT/libs/arm64-v8a/libtdjni.so"
