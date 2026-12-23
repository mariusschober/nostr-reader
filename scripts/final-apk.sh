#!/usr/bin/env bash
# Builds the release APK on the Mac whose debug key signed the installed app, and updates that app.
#
#   scripts/final-apk.sh            build it and show who signed it
#   scripts/final-apk.sh --install  also update the app on the one connected phone
#
# Android takes an update only from the same key. If the keys differ, this script stops. Never
# uninstall the app to get around that: the library and the pairing keys go with it.
set -euo pipefail
cd "$(dirname "$0")/.."
sdk="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
tools="$(ls -d "$sdk"/build-tools/* | sort -V | tail -1)"
adb="$sdk/platform-tools/adb"
signer() { "$tools/apksigner" verify --print-certs "$1" | sed -n 's/.*certificate SHA-256 digest: //p' | sed -n 1p; }

(cd android && ANDROID_HOME="$sdk" ./gradlew --console=plain -q :app:assembleRelease)
apk="android/app/build/outputs/apk/release/app-release.apk"
new="$(signer "$apk")"
[ -n "$new" ] || { echo "The APK is not signed." >&2; exit 1; }
echo "Built $apk"
"$tools/aapt2" dump badging "$apk" | sed -n 1p
echo "Signed by $new"
[ "${1:-}" = "--install" ] || exit 0

[ "$("$adb" devices | grep -c 'device$')" = 1 ] || { echo "Connect exactly one phone." >&2; exit 1; }
installed="$("$adb" shell pm path com.reader.app | tr -d '\r' | sed -n 's/^package:\(.*base\.apk\)$/\1/p' || true)"
[ -n "$installed" ] || { echo "The app is not on this phone, so this would not be an update. Nothing was installed." >&2; exit 1; }
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
"$adb" pull "$installed" "$work/installed.apk" >/dev/null
old="$(signer "$work/installed.apk")"
[ "$old" = "$new" ] || { echo "The installed app was signed by $old. Nothing was installed. Do not uninstall it." >&2; exit 1; }
read -r -p "Has an encrypted backup been made in the app (Settings, Encrypted backup)? Type yes: " answer
[ "$answer" = yes ] || { echo "Nothing was installed." >&2; exit 1; }
"$adb" install -r "$apk"
