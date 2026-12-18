#!/usr/bin/env bash
# End-to-end test of the production receiver against an independent Python sender.
#
#   compile production protocol classes (+ android.util.Log stub) -> start the real AirDropServer
#   -> have the Python client behave like an iPhone (/Discover, /Ask, /Upload)
#   -> assert the files landed and that a declined /Ask yields 403.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
JAVAC=${JAVAC:-javac}
JAVA=${JAVA:-java}
OUT=${TMPDIR:-/tmp}/samdrop-interop
PORT=${PORT:-18770}
INCOMING=$OUT/incoming

rm -rf "$OUT" && mkdir -p "$OUT" "$INCOMING"

SRC="$ROOT/app/src/main/java/com/arvex/samdrop/plist/BinaryPlist.java
$ROOT/app/src/main/java/com/arvex/samdrop/proto/Cpio.java
$ROOT/app/src/main/java/com/arvex/samdrop/proto/UploadStream.java
$ROOT/app/src/main/java/com/arvex/samdrop/proto/SelfSignedCert.java
$ROOT/app/src/main/java/com/arvex/samdrop/net/Http.java
$ROOT/app/src/main/java/com/arvex/samdrop/util/Logs.java
$ROOT/app/src/main/java/com/arvex/samdrop/airdrop/Identity.java
$ROOT/app/src/main/java/com/arvex/samdrop/airdrop/AirDropServer.java
$ROOT/app/src/main/java/com/arvex/samdrop/airdrop/AirDropEndpoint.java
$ROOT/app/src/main/java/com/arvex/samdrop/airdrop/Prompts.java
$ROOT/tools/java-tests/stubs/android/util/Log.java
$ROOT/tools/java-tests/InteropServer.java"

echo "==> compiling receiver for the JVM"
# shellcheck disable=SC2086
"$JAVAC" -nowarn -encoding UTF-8 -d "$OUT" $SRC

echo "==> starting receiver on port $PORT"
"$JAVA" -cp "$OUT" InteropServer "$PORT" "$INCOMING" > "$OUT/server.log" 2>&1 &
SERVER_PID=$!
trap 'kill $SERVER_PID 2>/dev/null || true' EXIT

for _ in $(seq 1 60); do
  if grep -q '^PORT ' "$OUT/server.log"; then break; fi
  if ! kill -0 $SERVER_PID 2>/dev/null; then
    echo "receiver died during startup:" >&2
    cat "$OUT/server.log" >&2
    exit 1
  fi
  sleep 0.25
done

BOUND_PORT=$(sed -n 's/^PORT \([0-9]*\)$/\1/p' "$OUT/server.log" | head -1)
if [ -z "$BOUND_PORT" ]; then
  echo "receiver did not report a port" >&2
  cat "$OUT/server.log" >&2
  exit 1
fi

echo "==> python sender (acting as an iPhone)"
python3 "$ROOT/tools/java-tests/airdrop_client.py" "$BOUND_PORT" "$INCOMING"

echo
echo "==> receiver log"
sed 's/^/    /' "$OUT/server.log"
kill $SERVER_PID 2>/dev/null || true
wait $SERVER_PID 2>/dev/null || true
trap - EXIT

echo
echo "==> declined /Ask must yield 403"
DECLINE_DIR=$OUT/declined
mkdir -p "$DECLINE_DIR"
"$JAVA" -cp "$OUT" InteropServer "$((PORT + 1))" "$DECLINE_DIR" --reject > "$OUT/reject.log" 2>&1 &
REJECT_PID=$!
trap 'kill $REJECT_PID 2>/dev/null || true' EXIT
for _ in $(seq 1 60); do
  if grep -q '^PORT ' "$OUT/reject.log"; then break; fi
  sleep 0.25
done
REJECT_PORT=$(sed -n 's/^PORT \([0-9]*\)$/\1/p' "$OUT/reject.log" | head -1)
python3 "$ROOT/tools/java-tests/airdrop_client.py" "$REJECT_PORT" "" --reject
kill $REJECT_PID 2>/dev/null || true
wait $REJECT_PID 2>/dev/null || true
trap - EXIT

echo
echo "interop tests passed"
