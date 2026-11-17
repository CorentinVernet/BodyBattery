#!/usr/bin/env bash
# Diagnostic de la liaison montre -> téléphone, version Git Bash / MSYS2.
#
#   ./diagnostic.sh            état des appareils + dernières traces
#   ./diagnostic.sh -f         suit les traces en direct (Ctrl+C pour arrêter)
#   ./diagnostic.sh -i         installe l'APK sur les appareils connectés
#
# Sous Windows, préfère ./diagnostic.ps1 dans PowerShell : ce script existe pour
# ceux qui travaillent en Git Bash.

set -u

RACINE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SUIVRE=0
INSTALLER=0
for arg in "$@"; do
  case "$arg" in
    -f|--suivre) SUIVRE=1 ;;
    -i|--installer) INSTALLER=1 ;;
  esac
done

trouver_adb() {
  if command -v adb >/dev/null 2>&1; then command -v adb; return; fi
  for c in "/c/platform-tools/adb.exe" "/c/Android/Sdk/platform-tools/adb.exe" \
           "$LOCALAPPDATA/Android/Sdk/platform-tools/adb.exe"; do
    [ -x "$c" ] && { echo "$c"; return; }
  done
  echo ""
}
ADB="$(trouver_adb)"
if [ -z "$ADB" ]; then
  echo "adb introuvable. Installe les platform-tools ou ajoute-les au PATH." >&2
  exit 1
fi

echo "=== Appareils ==="
# La montre peut apparaître deux fois (USB/Wi-Fi direct et transport TLS) :
# on déduplique par modèle en gardant l'adresse IP, plus stable.
LISTE_BRUTE="$("$ADB" devices -l | tail -n +2 | grep -E '[^[:space:]]' || true)"
LISTE=""
declare -A VUS
while read -r ligne; do
  [ -z "$ligne" ] && continue
  id="$(echo "$ligne" | awk '{print $1}')"
  modele="$(echo "$ligne" | sed -n 's/.*model:\([^ ]*\).*/\1/p')"
  modele="${modele:-inconnu}"
  type="téléphone"
  case "$ligne" in *watch*|*WATCH*|*SM_L*) type="montre" ;; esac
  cle="$type|$modele"
  if [ -n "${VUS[$cle]:-}" ]; then
    # on garde l'adresse IP si elle arrive après le transport TLS
    case "$id" in
      [0-9]*.[0-9]*.[0-9]*.[0-9]*) LISTE="$(echo "$LISTE" | grep -v "^${VUS[$cle]} " || true)" ;;
      *) continue ;;
    esac
  fi
  VUS[$cle]="$id"
  LISTE="$LISTE$id $modele $type"$'\n'
  echo "  $id  $modele  $type"
done <<< "$LISTE_BRUTE"

if [ -z "$LISTE" ]; then
  echo "Aucun appareil exploitable."
  exit 0
fi

if [ "$INSTALLER" = "1" ]; then
  echo
  echo "=== Installation ==="
  while read -r id modele type; do
    [ -z "${id:-}" ] && continue
    case "$type" in
      montre) apk="$RACINE/wear/build/outputs/apk/debug/wear-debug.apk" ;;
      *)      apk="$RACINE/mobile/build/outputs/apk/debug/mobile-debug.apk" ;;
    esac
    echo "  $id [$type]  <-  $(basename "$apk")"
    "$ADB" -s "$id" install -r "$apk" | tail -2
  done <<< "$LISTE"
fi

if [ "$SUIVRE" = "1" ]; then
  echo
  echo "=== Traces en direct (Ctrl+C pour arrêter) ==="
  echo "Démarre la mesure sur la montre, garde l'app ouverte sur le téléphone."
  echo
  # Un adb par appareil : c'est ce qui évite « more than one device/emulator ».
  pids=""
  while read -r id modele type; do
    [ -z "${id:-}" ] && continue
    echo "--- $id [$type] ---"
    "$ADB" -s "$id" logcat -v time -s BatteryService:V CollecteService:V Capteurs:V EtatPartage:V &
    pids="$pids $!"
  done <<< "$LISTE"
  trap 'kill $pids 2>/dev/null; exit 0' INT TERM
  wait
else
  echo
  echo "=== Dernières traces utiles ==="
  while read -r id modele type; do
    [ -z "${id:-}" ] && continue
    echo "--- $id [$type] ---"
    "$ADB" -s "$id" logcat -d -v time -t 300 | grep -E "$MOTIF" | tail -20
  done <<< "$LISTE"
  echo
  echo "Pour suivre en direct : ./diagnostic.sh -f"
fi
