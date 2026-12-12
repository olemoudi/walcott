#!/usr/bin/env bash
# Makes Walcott the Device Owner of a child's device from a computer, over adb.
#
# For devices whose setup wizard has no QR reader (the "tap six times" screen only exists on
# Google's setup wizard): Android music players, tablets without Google services, phones whose
# camera cannot be used during setup. It does what the QR does — install Walcott and make it the
# Device Owner — and on top grants usage access, which the QR route leaves to the setup list.
#
# Before running it, on the device:
#   1. Factory-reset it (or start from new) and go through the setup WITHOUT adding any account.
#   2. Settings > About > tap "Build number" 7 times; then Developer options > USB debugging on.
#   3. Connect it by USB and accept the "Allow USB debugging?" prompt.
#
# Usage: scripts/enroll-adb.sh [walcott.apk]
#   Without an argument it downloads the latest release. With several devices connected, pick one
#   with ANDROID_SERIAL=<serial>.
#
# Afterwards, open Walcott on the device and join the family: scan the pairing QR, or type the
# code the parent's phone shows under "Can't scan it?".
set -euo pipefail

PACKAGE="es.makensi.android.walcott"
ADMIN="$PACKAGE/$PACKAGE.WalcottAdminReceiver"
APK_URL="https://github.com/olemoudi/walcott/releases/latest/download/walcott.apk"
# Packages that register account authenticators. Device Owner is refused while any is enabled,
# even with no account on the device ("there are already some accounts on the device"), so they
# are switched off for the one command and back on straight after (see parent-sim/README.md).
AUTHENTICATORS=(com.google.android.gms com.google.android.gsf com.google.android.gm)

say() { printf '\n== %s\n' "$*"; }
fail() { printf '\nenroll-adb: %s\n' "$*" >&2; exit 1; }

command -v adb >/dev/null || fail "adb not found. Install Android platform-tools and put adb on the PATH."

say "Looking for the device"
state="$(adb get-state 2>&1 || true)"
[[ "$state" == "device" ]] || fail "no device ready ($state). Is USB debugging on and the prompt accepted? With several devices, set ANDROID_SERIAL."
sh() { adb shell "$@" | tr -d '\r'; }
sdk="$(sh getprop ro.build.version.sdk)"
echo "$(sh getprop ro.product.manufacturer) $(sh getprop ro.product.model), Android $(sh getprop ro.build.version.release) (API $sdk)"
(( sdk >= 29 )) || fail "Walcott needs Android 10 (API 29) or newer."

owner="$(sh dumpsys device_policy | sed -n '/Device Owner:/,/^$/p' | grep -o 'admin=ComponentInfo{[^}]*}' | head -1 || true)"
if [[ -n "$owner" ]]; then
  [[ "$owner" == *"$PACKAGE"* ]] && { echo "Walcott is already the Device Owner. Nothing to do."; exit 0; }
  fail "this device already has another Device Owner ($owner). Factory-reset it first."
fi
users="$(sh pm list users | grep -c 'UserInfo{' || true)"
(( users <= 1 )) || fail "the device has $users users. Remove the extra users (or factory-reset) first."
accounts="$(sh dumpsys account | sed -n 's/^ *Accounts: *\([0-9]*\).*/\1/p' | head -1)"
[[ "${accounts:-0}" == "0" ]] || fail "the device has $accounts account(s). Remove them in Settings > Accounts (or factory-reset and skip adding one), then run this again."

apk="${1:-}"
if [[ -z "$apk" ]]; then
  say "Downloading the latest Walcott"
  tmp="$(mktemp -d)"
  trap 'rm -rf "$tmp"' EXIT
  apk="$tmp/walcott.apk"
  curl -fL --progress-bar -o "$apk" "$APK_URL" || fail "could not download $APK_URL"
fi
[[ -f "$apk" ]] || fail "APK not found: $apk"

say "Installing Walcott"
adb install -r "$apk" || fail "the install was refused (see above)."

say "Making Walcott the Device Owner"
disabled=()
reenable() {
  for pkg in ${disabled[@]+"${disabled[@]}"}; do sh pm enable "$pkg" >/dev/null 2>&1 || echo "WARNING: could not re-enable $pkg: run 'adb shell pm enable $pkg'"; done
  disabled=()
}
trap 'reenable; [[ -n "${tmp:-}" ]] && rm -rf "$tmp"' EXIT
for pkg in "${AUTHENTICATORS[@]}"; do
  if sh pm list packages -e "$pkg" | grep -qx "package:$pkg"; then
    sh pm disable-user --user 0 "$pkg" >/dev/null && disabled+=("$pkg")
  fi
done
# Android forgets a disabled package's account providers a few seconds after the fact (measured on an
# API 35 emulator: four providers, gone ~5 s later), and refuses until it has. Retried while the refusal
# is about accounts.
for _ in $(seq 1 10); do
  result="$(sh dpm set-device-owner "$ADMIN" 2>&1 || true)"
  [[ "$result" == *accounts* ]] || break
  sleep 1
done
reenable
echo "$result"
if [[ "$result" != *"Success"* ]]; then
  case "$result" in
    *accounts*) fail "Android still sees an account or an account provider. Remove every account, or factory-reset and skip adding one. On some brands another app registers accounts too: look for it in Settings > Accounts." ;;
    *"already provisioned"*|*"already set up"*) fail "Android says the device is already set up for another owner. Factory-reset it." ;;
    *) fail "Android refused (see above)." ;;
  esac
fi

say "Granting usage access"
# Budgets count down from usage stats; a Device Owner cannot grant itself this one (it is an app op).
sh appops set "$PACKAGE" GET_USAGE_STATS allow || echo "WARNING: could not grant usage access; Walcott's setup list will ask for it."

say "Opening Walcott"
sh am start -n "$PACKAGE/.MainActivity" >/dev/null || true
cat <<'EOF'

Done. On the device:
  1. Choose "This is the phone being looked after".
  2. Join the family: scan the pairing QR, or tap "Type a code" and type the code the parent's
     phone shows under "Can't scan it?".
  3. Follow the setup list it opens. You can switch USB debugging off afterwards; once the family
     protects debugging, Walcott switches it off itself.
EOF
