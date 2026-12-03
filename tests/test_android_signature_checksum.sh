#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

export ANDROID_HOME="$TMP_DIR/android-sdk"
mkdir -p "$ANDROID_HOME/build-tools/35.0.0" "$TMP_DIR/apk"
touch "$TMP_DIR/apk/test.apk"
cat > "$ANDROID_HOME/build-tools/35.0.0/apksigner" <<'FAKE_APKSIGNER'
#!/usr/bin/env bash
printf '%s\n' "${FAKE_APKSIGNER_OUTPUT:?}"
FAKE_APKSIGNER
chmod +x "$ANDROID_HOME/build-tools/35.0.0/apksigner"

DIGEST="0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
EXPECTED="$(python3 - "$DIGEST" <<'PY'
import base64
import sys
print(base64.urlsafe_b64encode(bytes.fromhex(sys.argv[1])).decode().rstrip('='))
PY
)"

FAKE_APKSIGNER_OUTPUT="V2 Signer: certificate SHA-256 digest: $DIGEST" \
  "$ROOT/scripts/android-signature-checksum.sh" "$TMP_DIR/apk/test.apk" > "$TMP_DIR/actual"
[[ "$(cat "$TMP_DIR/actual")" == "$EXPECTED" ]]

FAKE_APKSIGNER_OUTPUT="Signer #1 certificate SHA-256 digest: $DIGEST" \
  "$ROOT/scripts/android-signature-checksum.sh" "$TMP_DIR/apk/test.apk" > "$TMP_DIR/actual"
[[ "$(cat "$TMP_DIR/actual")" == "$EXPECTED" ]]

if FAKE_APKSIGNER_OUTPUT='Verified using v2 scheme (APK Signature Scheme v2): true' \
  "$ROOT/scripts/android-signature-checksum.sh" "$TMP_DIR/apk/test.apk" > "$TMP_DIR/actual" 2> "$TMP_DIR/error"; then
  echo 'expected missing signer digest to fail' >&2
  exit 1
fi
[[ ! -s "$TMP_DIR/actual" ]]
grep -q 'could not read signing certificate digest' "$TMP_DIR/error"

echo 'Android signature checksum tests passed'
