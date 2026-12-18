#!/usr/bin/env bash
# Builds and signs SamDrop without Gradle, straight from the Android SDK command-line tools.
#
# Required environment (auto-detected from ANDROID_HOME / ANDROID_SDK_ROOT when unset):
#   ANDROID_JAR   path to platforms/android-34/android.jar
#   BUILD_TOOLS   path to build-tools/34.x or newer (needs aapt2, d8, zipalign, apksigner)
#   JAVA_HOME     a JDK 17 installation (javac + keytool)
#
# Usage: tools/build-apk.sh [--release|--debug] [--version-name 1.0.0] [--version-code 1]
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
APP=$ROOT/app/src/main
OUT=$ROOT/dist
VERSION_NAME="1.0.0"
VERSION_CODE="1"
MODE="release"
KEYSTORE=${SAMDROP_KEYSTORE:-$ROOT/keystore/samdrop-dev.jks}
KEYSTORE_PASS=${SAMDROP_KEYSTORE_PASS:-samdrop}
KEY_ALIAS=${SAMDROP_KEY_ALIAS:-samdrop}

while [ $# -gt 0 ]; do
  case "$1" in
    --debug) MODE="debug" ;;
    --release) MODE="release" ;;
    --version-name) VERSION_NAME="$2"; shift ;;
    --version-code) VERSION_CODE="$2"; shift ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
  shift
done

SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
if [ -z "${ANDROID_JAR:-}" ]; then
  if [ -n "$SDK" ]; then ANDROID_JAR="$SDK/platforms/android-34/android.jar"; fi
fi
if [ -z "${BUILD_TOOLS:-}" ] && [ -n "$SDK" ]; then
  BUILD_TOOLS=$(ls -d "$SDK"/build-tools/* 2>/dev/null | sort -V | tail -1 || true)
fi
if [ -z "${JAVA_HOME:-}" ] && command -v javac >/dev/null 2>&1; then
  JAVA_HOME=$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")
fi

for var in ANDROID_JAR BUILD_TOOLS JAVA_HOME; do
  if [ -z "${!var:-}" ] || [ ! -e "${!var}" ]; then
    echo "error: $var is not set or does not exist (${!var:-<empty>})" >&2
    exit 2
  fi
done

# the d8 / apksigner wrappers are shell scripts that call `java` from PATH
export PATH="$JAVA_HOME/bin:$PATH"

AAPT2="$BUILD_TOOLS/aapt2"
D8="$BUILD_TOOLS/d8"
ZIPALIGN="$BUILD_TOOLS/zipalign"
APKSIGNER="$BUILD_TOOLS/apksigner"
JAVAC="$JAVA_HOME/bin/javac"
KEYTOOL="$JAVA_HOME/bin/keytool"
JAVA="$JAVA_HOME/bin/java"
for tool in "$AAPT2" "$D8" "$ZIPALIGN" "$APKSIGNER" "$JAVAC"; do
  [ -x "$tool" ] || { echo "error: missing $tool" >&2; exit 2; }
done

BUILD=$OUT/build
rm -rf "$BUILD"
mkdir -p "$BUILD"/{res,gen,classes,dex} "$OUT"

echo "==> 1/6 aapt2 compile"
"$AAPT2" compile --dir "$APP/res" -o "$BUILD/res/resources.zip"

echo "==> 2/6 aapt2 link"
"$AAPT2" link \
  -o "$BUILD/unsigned.apk" \
  -I "$ANDROID_JAR" \
  --manifest "$APP/AndroidManifest.xml" \
  -R "$BUILD/res/resources.zip" \
  --java "$BUILD/gen" \
  --min-sdk-version 29 \
  --target-sdk-version 34 \
  --version-code "$VERSION_CODE" \
  --version-name "$VERSION_NAME" \
  --auto-add-overlay

echo "==> 3/6 javac"
find "$APP/java" -name '*.java' > "$BUILD/sources.txt"
find "$BUILD/gen" -name '*.java' >> "$BUILD/sources.txt"
# android.jar goes on the classpath (not the boot classpath): javac needs the JDK's
# LambdaMetafactory to compile lambdas, and d8 desugars them for the device anyway.
"$JAVAC" -nowarn -Xlint:-options -encoding UTF-8 -source 8 -target 8 \
  -classpath "$ANDROID_JAR" \
  -d "$BUILD/classes" \
  "@$BUILD/sources.txt"

echo "==> 4/6 d8 (dex)"
find "$BUILD/classes" -name '*.class' > "$BUILD/classes.txt"
"$D8" --release --min-api 29 --lib "$ANDROID_JAR" --output "$BUILD/dex" "@$BUILD/classes.txt"

echo "==> 5/6 package + zipalign"
cp "$BUILD/unsigned.apk" "$BUILD/withclasses.apk"
(cd "$BUILD/dex" && zip -q "$BUILD/withclasses.apk" classes.dex)
"$ZIPALIGN" -f -p 4 "$BUILD/withclasses.apk" "$BUILD/aligned.apk"

echo "==> 6/6 sign"
if [ "$MODE" = "debug" ]; then
  SIGNED="$OUT/SamDrop-$VERSION_NAME-debug.apk"
  if [ ! -f "$KEYSTORE" ]; then
    mkdir -p "$(dirname "$KEYSTORE")"
    "$KEYTOOL" -genkeypair -keystore "$KEYSTORE" -storepass "$KEYSTORE_PASS" -keypass "$KEYSTORE_PASS" \
      -alias "$KEY_ALIAS" -keyalg RSA -keysize 2048 -validity 10000 \
      -dname "CN=SamDrop Debug, O=Arvex-GH, C=DE" >/dev/null 2>&1
  fi
else
  SIGNED="$OUT/SamDrop-$VERSION_NAME.apk"
  if [ ! -f "$KEYSTORE" ]; then
    mkdir -p "$(dirname "$KEYSTORE")"
    echo "    generating release key at $KEYSTORE"
    "$KEYTOOL" -genkeypair -keystore "$KEYSTORE" -storepass "$KEYSTORE_PASS" -keypass "$KEYSTORE_PASS" \
      -alias "$KEY_ALIAS" -keyalg RSA -keysize 4096 -validity 10000 \
      -dname "CN=SamDrop, O=Arvex-GH, C=DE" >/dev/null 2>&1
  fi
fi

"$APKSIGNER" sign \
  --ks "$KEYSTORE" --ks-pass "pass:$KEYSTORE_PASS" --key-pass "pass:$KEYSTORE_PASS" \
  --ks-key-alias "$KEY_ALIAS" \
  --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true \
  --out "$SIGNED" "$BUILD/aligned.apk"

"$APKSIGNER" verify --print-certs "$SIGNED" | head -5

echo
echo "APK: $SIGNED"
ls -la "$SIGNED"
