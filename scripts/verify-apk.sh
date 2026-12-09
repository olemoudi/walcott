#!/usr/bin/env bash
# Checks a signed APK before anyone can install it, and fails loudly instead of shipping:
#   1. it verifies with APK Signature Scheme v3 (sign-apk.sh adds v2 too, but for minSdk 29
#      apksigner verifies only the strongest scheme and reports v2 as false);
#   2. it has exactly one signer, and that signer's certificate is the one the enrollment QR pins
#      (DeviceOwnerProvisioning.PUBLISHED_SIGNATURE_CHECKSUM). Android's provisioning compares the
#      QR's checksum against the downloaded APK's certificate; 0.107 to 0.111 shipped a QR no phone
#      could use, and nothing but a manual check on an emulator would have caught a repeat. The
#      pinned checksum is also the one statement in the tree of which key is the release key;
#   3. it carries no rotation lineage (the app was started over on a new key with the
#      es.makensi.android.walcott package; see docs/signing.md);
#   4. native libraries are aligned for 16 KB pages.
#
# Usage: scripts/verify-apk.sh <signed.apk>
set -euo pipefail

apk="${1:?usage: verify-apk.sh <signed.apk>}"
repo="$(cd "$(dirname "$0")/.." && pwd)"
local_prop() { grep -E "^$1=" "$repo/local.properties" 2>/dev/null | head -1 | cut -d= -f2- || true; }
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$(local_prop sdk.dir)}}"
build_tools="$(ls -d "$sdk"/build-tools/*/ 2>/dev/null | sort -V | tail -1)"
[[ -n "$build_tools" ]] || { echo "verify-apk: no build-tools under $sdk" >&2; exit 2; }
fail() { echo "verify-apk: FAILED: $*" >&2; exit 1; }

verify="$("${build_tools}apksigner" verify -v --print-certs "$apk")" || fail "apksigner verify"
grep -q 'Verified using v3 scheme (APK Signature Scheme v3): true' <<<"$verify" || fail "not verified with v3"

pinned="$(grep -oP 'PUBLISHED_SIGNATURE_CHECKSUM\s*=\s*"\K[^"]+' \
  "$repo/app/src/main/kotlin/es/makensi/android/walcott/provisioning/DeviceOwnerProvisioning.kt")"
[[ -n "$pinned" ]] || fail "could not read PUBLISHED_SIGNATURE_CHECKSUM"
expected="$(python3 -c 'import base64,sys; print(base64.urlsafe_b64decode(sys.argv[1] + "=").hex())' "$pinned")"

# Every signer apksigner reports, whatever it calls them ("Signer #1", or "Signer (minSdkVersion=…)"
# in newer build-tools), must be the release key: one certificate, the pinned one.
signers="$(grep -oP 'certificate SHA-256 digest: \K[0-9a-f]{64}' <<<"$verify" | sort -u)"
if [[ "$signers" != "$expected" ]]; then
  grep -E 'Signer|Verified using' <<<"$verify" >&2 || true
  fail "not signed with the release key only (expected $expected, saw: ${signers//$'\n'/ })"
fi

if "${build_tools}apksigner" lineage --in "$apk" --print-certs >/dev/null 2>&1; then
  fail "the APK carries a signing lineage; releases are signed without one"
fi

"${build_tools}zipalign" -c -P 16 4 "$apk" >/dev/null || fail "native libraries not 16 KB aligned"

echo "verify-apk: OK — v3, release key ${expected:0:8}… (the enrollment QR's), no lineage, 16 KB aligned"
