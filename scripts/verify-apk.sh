#!/usr/bin/env bash
# Checks a signed APK before anyone can install it, and fails loudly instead of shipping:
#   1. it verifies with APK Signature Scheme v3 (the only scheme that can carry the rotation);
#   2. it is signed by the CURRENT key, the newest certificate in signing/walcott.lineage;
#   3. the OLDEST certificate in the APK's own lineage is the one the enrollment QR pins
#      (DeviceOwnerProvisioning.PUBLISHED_SIGNATURE_CHECKSUM). Android's provisioning compares
#      the QR's checksum against that certificate; 0.107 to 0.111 shipped a QR no phone could
#      use, and nothing but a manual check on an emulator would have caught a repeat;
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

# The SHA-256 of signer #N, as apksigner prints it for a lineage (from a lineage file or an APK).
lineage_digest() { # <lineage-or-apk> <first|last>
  "${build_tools}apksigner" lineage --in "$1" --print-certs \
    | grep -E 'Signer #[0-9]+ in lineage certificate SHA-256 digest' \
    | { if [[ "$2" == first ]]; then head -1; else tail -1; fi; } \
    | awk '{print $NF}'
}

verify="$("${build_tools}apksigner" verify -v --print-certs "$apk")" || fail "apksigner verify"
grep -q 'Verified using v3 scheme (APK Signature Scheme v3): true' <<<"$verify" || fail "not verified with v3"

current="$(lineage_digest "$repo/signing/walcott.lineage" last)"
[[ -n "$current" ]] || fail "could not read the current key from signing/walcott.lineage"
# Every signer apksigner reports, whatever it calls them ("Signer #1", or "Signer (minSdkVersion=…)"
# in newer build-tools), must be the current key: one signer, and it is the newest in the lineage.
signers="$(grep -oP 'certificate SHA-256 digest: \K[0-9a-f]{64}' <<<"$verify" | sort -u)"
if [[ "$signers" != "$current" ]]; then
  grep -E 'Signer|Verified using' <<<"$verify" >&2 || true
  fail "not signed with the current key only (expected $current, saw: ${signers//$'\n'/ })"
fi

original="$(lineage_digest "$apk" first)"
[[ -n "$original" ]] || fail "the APK carries no signing lineage"
checksum="$(python3 -c 'import base64,sys; print(base64.urlsafe_b64encode(bytes.fromhex(sys.argv[1])).decode().rstrip("="))' "$original")"
pinned="$(grep -oP 'PUBLISHED_SIGNATURE_CHECKSUM\s*=\s*"\K[^"]+' \
  "$repo/app/src/main/kotlin/dev/walcott/provisioning/DeviceOwnerProvisioning.kt")"
[[ "$checksum" == "$pinned" ]] \
  || fail "enrollment QR checksum $pinned does not match the APK's original certificate ($checksum)"

"${build_tools}zipalign" -c -P 16 4 "$apk" >/dev/null || fail "native libraries not 16 KB aligned"

echo "verify-apk: OK — v3, current key ${current:0:8}…, QR checksum matches, 16 KB aligned"
