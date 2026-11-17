#!/usr/bin/env bash
# Watch -> phone link diagnostics, for Git Bash / MSYS2.
#
#   ./diagnostic.sh            device state + recent logs
#   ./diagnostic.sh -f         follow logs live (Ctrl+C to stop)
#   ./diagnostic.sh -i         install the APK on the connected devices
#
# On Windows, prefer ./diagnostic.ps1 in PowerShell: this script exists for
# people working in Git Bash.

set -u

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
FOLLOW=0
INSTALL=0
for arg in "$@"; do
  case "$arg" in
    -f|--follow) FOLLOW=1 ;;
    -i|--install) INSTALL=1 ;;
  esac
done

# Tags emitted by the app, used to filter logcat.
TAGS="BatteryService MeasurementServer NsdAdvertiser SharedState CollectionService Sensors PhoneDiscovery WatchState"
PATTERN="BatteryService|MeasurementServer|NsdAdvertiser|SharedState|CollectionService|Sensors|PhoneDiscovery|WatchState|health|Health"

find_adb() {
  if command -v adb >/dev/null 2>&1; then command -v adb; return; fi
  for c in "/c/platform-tools/adb.exe" "/c/Android/Sdk/platform-tools/adb.exe" \
           "$LOCALAPPDATA/Android/Sdk/platform-tools/adb.exe"; do
    [ -x "$c" ] && { echo "$c"; return; }
  done
  echo ""
}
ADB="$(find_adb)"
if [ -z "$ADB" ]; then
  echo "adb not found. Install platform-tools or add them to PATH." >&2
  exit 1
fi

echo "=== Devices ==="
# The watch may appear twice (direct USB/Wi-Fi and TLS transport): we deduplicate
# by model, keeping the IP address, which is more stable.
RAW_LIST="$("$ADB" devices -l | tail -n +2 | grep -E '[^[:space:]]' || true)"
LIST=""
declare -A SEEN
while read -r line; do
  [ -z "$line" ] && continue
  id="$(echo "$line" | awk '{print $1}')"
  model="$(echo "$line" | sed -n 's/.*model:\([^ ]*\).*/\1/p')"
  model="${model:-unknown}"
  kind="phone"
  case "$line" in *watch*|*WATCH*|*SM_L*) kind="watch" ;; esac
  key="$kind|$model"
  if [ -n "${SEEN[$key]:-}" ]; then
    # keep the IP address if it shows up after the TLS transport
    case "$id" in
      [0-9]*.[0-9]*.[0-9]*.[0-9]*) LIST="$(echo "$LIST" | grep -v "^${SEEN[$key]} " || true)" ;;
      *) continue ;;
    esac
  fi
  SEEN[$key]="$id"
  LIST="$LIST$id $model $kind"$'\n'
  echo "  $id  $model  $kind"
done <<< "$RAW_LIST"

if [ -z "$LIST" ]; then
  echo "No usable device."
  exit 0
fi

if [ "$INSTALL" = "1" ]; then
  echo
  echo "=== Installation ==="
  while read -r id model kind; do
    [ -z "${id:-}" ] && continue
    case "$kind" in
      watch) apk="$ROOT/wear/build/outputs/apk/debug/wear-debug.apk" ;;
      *)     apk="$ROOT/mobile/build/outputs/apk/debug/mobile-debug.apk" ;;
    esac
    echo "  $id [$kind]  <-  $(basename "$apk")"
    "$ADB" -s "$id" install -r "$apk" | tail -2
  done <<< "$LIST"
fi

if [ "$FOLLOW" = "1" ]; then
  echo
  echo "=== Live logs (Ctrl+C to stop) ==="
  echo "Start measuring on the watch, keep the app open on the phone."
  echo
  # One adb per device: this avoids "more than one device/emulator".
  pids=""
  tag_args=""
  for tag in $TAGS; do tag_args="$tag_args $tag:V"; done
  while read -r id model kind; do
    [ -z "${id:-}" ] && continue
    echo "--- $id [$kind] ---"
    "$ADB" -s "$id" logcat -v time -s $tag_args &
    pids="$pids $!"
  done <<< "$LIST"
  trap 'kill $pids 2>/dev/null; exit 0' INT TERM
  wait
else
  echo
  echo "=== Recent useful logs ==="
  while read -r id model kind; do
    [ -z "${id:-}" ] && continue
    echo "--- $id [$kind] ---"
    "$ADB" -s "$id" logcat -d -v time -t 400 | grep -E "$PATTERN" | tail -20
  done <<< "$LIST"
  echo
  echo "To follow live: ./diagnostic.sh -f"
fi