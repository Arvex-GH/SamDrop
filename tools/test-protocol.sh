#!/usr/bin/env bash
# Runs the pure-Java protocol tests (bplist codec, cpio, DVZip/gzip, DER certificate)
# on a desktop JVM. These classes have no Android dependencies, so they can be exercised
# without an emulator.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
JAVAC=${JAVAC:-javac}
JAVA=${JAVA:-java}
OUT=${TMPDIR:-/tmp}/samdrop-tests
FIXTURES=$OUT/fixtures
rm -rf "$OUT" && mkdir -p "$OUT" "$FIXTURES"

echo "==> generating golden plists with python3/plistlib"
python3 "$ROOT/tools/java-tests/plist_fixtures.py" fixtures "$FIXTURES"

SRC="
$ROOT/app/src/main/java/com/arvex/samdrop/plist/BinaryPlist.java
$ROOT/app/src/main/java/com/arvex/samdrop/proto/Cpio.java
$ROOT/app/src/main/java/com/arvex/samdrop/proto/UploadStream.java
$ROOT/app/src/main/java/com/arvex/samdrop/proto/SelfSignedCert.java
$ROOT/tools/java-tests/ProtocolTests.java
"

"$JAVAC" -nowarn -encoding UTF-8 -source 11 -target 11 -d "$OUT" $SRC
echo "==> running JVM protocol tests"
"$JAVA" -cp "$OUT" ProtocolTests "$FIXTURES"

echo "==> cross-checking the Java-written plist with plistlib"
python3 "$ROOT/tools/java-tests/plist_fixtures.py" check "$FIXTURES/java-response.plist"
