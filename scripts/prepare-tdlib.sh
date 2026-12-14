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
#
# The exact output layout of build-tdlib.sh has changed between TDLib
# versions, so instead of trusting one hard-coded path this script first
# tries the known locations and then searches the whole checkout (and the
# tdlib.zip archive, if that is all the build left behind). If nothing is
# found it prints a directory listing before failing, so the CI log alone
# shows where the build actually put its output.
set -euo pipefail

TDLIB_PINNED_COMMIT="ba53e6aefe05047ca11c476bfad519c5d580e7d5" # tdlib/td master, 2026-12-10, TDLib 1.8.72
SRC="${1:-tdlib-src}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$ROOT/tdlib-out"

if [ ! -d "$SRC" ]; then
  echo "ERROR: TDLib checkout '$SRC' not found." >&2
  exit 1
fi
SRC="$(cd "$SRC" && pwd)"

# First existing file among the arguments, or empty.
first_existing() {
  local f
  for f in "$@"; do
    if [ -f "$f" ]; then echo "$f"; return 0; fi
  done
  return 1
}

# Search the checkout for a file by name. Prints the best match:
# prefer paths under example/android/tdlib (the build output dir),
# then the shortest path. Debug/stripped duplicates lose to release ones.
find_in_tree() {
  local name="$1" extra_grep="${2:-}"
  local matches
  matches="$(find "$SRC" -type f -name "$name" 2>/dev/null || true)"
  [ -n "$matches" ] || return 1
  if [ -n "$extra_grep" ]; then
    local filtered
    filtered="$(printf '%s\n' "$matches" | grep -F "$extra_grep" || true)"
    [ -n "$filtered" ] && matches="$filtered"
  fi
  local release_matches
  release_matches="$(printf '%s\n' "$matches" | grep -v -i -e '/debug/' -e 'tdlib-debug' || true)"
  [ -n "$release_matches" ] && matches="$release_matches"
  printf '%s\n' "$matches" \
    | awk '{ print (index($0, "/example/android/tdlib/") ? 0 : 1), length($0), $0 }' \
    | sort -n -k1,1 -k2,2 \
    | head -n 1 \
    | cut -d' ' -f3-
}

dump_tree() {
  echo "---- TDLib checkout layout (for diagnosis) ----" >&2
  find "$SRC/example/android" -maxdepth 4 2>/dev/null | sort | head -n 200 >&2 || true
  echo "---- files named TdApi.java / Client.java / libtdjni.so / *.zip ----" >&2
  find "$SRC" \( -name 'TdApi.java' -o -name 'Client.java' \
      -o -name 'libtdjni.so' -o -name 'tdlib*.zip' \) 2>/dev/null | sort >&2 || true
  echo "----------------------------------------------" >&2
}

echo "==> Locating TdApi.java / Client.java / libtdjni.so under $SRC"

# --- Locate TdApi.java -------------------------------------------------------
TDAPI_JAVA="$(first_existing \
  "$SRC/example/android/tdlib/java/org/drinkless/tdlib/TdApi.java" \
  "$SRC/example/android/tdlib/java/TdApi.java" \
  || find_in_tree TdApi.java || true)"

# --- Locate libtdjni.so (arm64-v8a) ------------------------------------------
LIBTDJNI="$(first_existing \
  "$SRC/example/android/tdlib/libs/arm64-v8a/libtdjni.so" \
  "$SRC/example/android/tdlib/lib/arm64-v8a/libtdjni.so" \
  || find_in_tree libtdjni.so 'arm64-v8a' || true)"

# --- Fallback: unpack tdlib.zip if the build only left the archive ----------
if [ -z "$TDAPI_JAVA" ] || [ -z "$LIBTDJNI" ]; then
  ZIP="$(first_existing \
    "$SRC/example/android/tdlib/tdlib.zip" \
    "$SRC/example/android/tdlib.zip" \
    || find_in_tree tdlib.zip || true)"
  if [ -n "$ZIP" ] && command -v unzip >/dev/null 2>&1; then
    echo "Falling back to archive: $ZIP"
    UNZIP_DIR="$(mktemp -d)"
    unzip -q -o "$ZIP" -d "$UNZIP_DIR"
    [ -z "$TDAPI_JAVA" ] && TDAPI_JAVA="$(find "$UNZIP_DIR" -name TdApi.java | head -n 1 || true)"
    [ -z "$LIBTDJNI" ] && LIBTDJNI="$(find "$UNZIP_DIR" -path '*arm64-v8a*' -name libtdjni.so | head -n 1 || true)"
  fi
fi

if [ -z "$TDAPI_JAVA" ] || [ ! -f "$TDAPI_JAVA" ]; then
  echo "ERROR: TdApi.java not found anywhere under $SRC. Build TDLib first (see header)." >&2
  dump_tree
  exit 1
fi
if [ -z "$LIBTDJNI" ] || [ ! -f "$LIBTDJNI" ]; then
  echo "ERROR: arm64-v8a libtdjni.so not found anywhere under $SRC. Build TDLib first (see header)." >&2
  dump_tree
  exit 1
fi

# --- Locate Client.java: same dir as TdApi.java wins, then known spots -------
CLIENT_JAVA="$(first_existing \
  "$(dirname "$TDAPI_JAVA")/Client.java" \
  "$SRC/example/android/tdlib/java/org/drinkless/tdlib/Client.java" \
  "$SRC/example/java/org/drinkless/tdlib/Client.java" \
  || find_in_tree Client.java 'drinkless' || true)"
if [ -z "$CLIENT_JAVA" ] || [ ! -f "$CLIENT_JAVA" ]; then
  echo "ERROR: Client.java not found anywhere under $SRC." >&2
  dump_tree
  exit 1
fi

echo "TdApi.java : $TDAPI_JAVA"
echo "Client.java: $CLIENT_JAVA"
echo "libtdjni.so: $LIBTDJNI"

# Record provenance + checksums of exactly what goes into the APK.
echo "==> Copying TDLib output into $OUT"
mkdir -p "$OUT/java/org/drinkless/tdlib" "$OUT/libs/arm64-v8a" "$OUT/classes"
cp "$TDAPI_JAVA" "$OUT/java/org/drinkless/tdlib/"
cp "$CLIENT_JAVA" "$OUT/java/org/drinkless/tdlib/"
cp "$LIBTDJNI" "$OUT/libs/arm64-v8a/"
echo "==> Copy done"

# Compile the Java API into a jar so Gradle never has to compile the huge
# generated TdApi.java itself. The generated TdApi.java carries
# androidx.annotation annotations (inserted by AddIntDef.php), so javac
# needs annotation-1.4.0.jar on the classpath. build-tdlib.sh downloads
# that jar for its javadoc step but then deletes it
# (rm android.jar annotation-1.4.0.jar), so it is normally NOT present
# after the build — download the same pinned version ourselves if missing.
ANNOTATION_VERSION="1.4.0"
ANNOTATION_URL="https://maven.google.com/androidx/annotation/annotation/$ANNOTATION_VERSION/annotation-$ANNOTATION_VERSION.jar"
echo "==> Looking for annotation-$ANNOTATION_VERSION.jar in the TDLib checkout"
ANNOTATION_JAR="$(first_existing \
  "$SRC/example/android/annotation-$ANNOTATION_VERSION.jar" \
  || find_in_tree "annotation-$ANNOTATION_VERSION.jar" || true)"
DOWNLOADED_ANNOTATION_JAR=""
if [ -n "$ANNOTATION_JAR" ] && [ -f "$ANNOTATION_JAR" ]; then
  echo "==> Found annotation jar: $ANNOTATION_JAR"
else
  ANNOTATION_JAR="$OUT/annotation-$ANNOTATION_VERSION.jar"
  DOWNLOADED_ANNOTATION_JAR="$ANNOTATION_JAR"
  echo "==> Annotation jar not in checkout (build-tdlib.sh deletes it); downloading pinned $ANNOTATION_VERSION from $ANNOTATION_URL"
  download_ok=""
  if command -v curl >/dev/null 2>&1; then
    echo "==> Trying curl"
    if curl -fL --retry 3 -o "$ANNOTATION_JAR" "$ANNOTATION_URL"; then
      download_ok=1
    else
      echo "WARNING: curl download of annotation jar failed" >&2
    fi
  fi
  if [ -z "$download_ok" ] && command -v wget >/dev/null 2>&1; then
    echo "==> Trying wget"
    if wget -O "$ANNOTATION_JAR" "$ANNOTATION_URL"; then
      download_ok=1
    else
      echo "WARNING: wget download of annotation jar failed" >&2
    fi
  fi
  if [ -z "$download_ok" ] || [ ! -s "$ANNOTATION_JAR" ]; then
    echo "ERROR: could not download annotation-$ANNOTATION_VERSION.jar from $ANNOTATION_URL (tried curl and wget). javac cannot compile TdApi.java without it." >&2
    rm -f "$ANNOTATION_JAR"
    exit 1
  fi
  echo "==> Downloaded annotation jar: $ANNOTATION_JAR ($(stat -c%s "$ANNOTATION_JAR" 2>/dev/null || wc -c < "$ANNOTATION_JAR") bytes)"
fi

echo "==> Compiling TdApi.java + Client.java with javac (classpath: $ANNOTATION_JAR)"
javac -cp "$ANNOTATION_JAR" -d "$OUT/classes" \
  "$OUT/java/org/drinkless/tdlib/TdApi.java" \
  "$OUT/java/org/drinkless/tdlib/Client.java"
echo "==> javac done; packaging tdlib.jar"
jar cf "$OUT/tdlib.jar" -C "$OUT/classes" .
rm -rf "$OUT/classes"
# The downloaded jar was only a compile-time dependency; do not ship it.
[ -n "$DOWNLOADED_ANNOTATION_JAR" ] && rm -f "$DOWNLOADED_ANNOTATION_JAR"
echo "==> tdlib.jar packaged"

echo "==> Writing PROVENANCE.txt with checksums"
{
  echo "tdlib_commit=$TDLIB_PINNED_COMMIT"
  echo "built_at=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  echo "tdapi_java_source=${TDAPI_JAVA#"$SRC"/}"
  echo "client_java_source=${CLIENT_JAVA#"$SRC"/}"
  echo "libtdjni_source=${LIBTDJNI#"$SRC"/}"
  (cd "$OUT" && sha256sum java/org/drinkless/tdlib/TdApi.java \
      java/org/drinkless/tdlib/Client.java tdlib.jar libs/arm64-v8a/libtdjni.so)
} > "$OUT/PROVENANCE.txt"

echo "TDLib prepared in $OUT"
cat "$OUT/PROVENANCE.txt"
ls -lh "$OUT/libs/arm64-v8a/libtdjni.so"
