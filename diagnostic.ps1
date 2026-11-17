# Aide au diagnostic de la liaison montre -> téléphone.
#
#   .\diagnostic.ps1                 -> état des appareils + dernières traces
#   .\diagnostic.ps1 -Suivre         -> suit les traces en direct (Ctrl+C pour arrêter)
#   .\diagnostic.ps1 -Sources        -> liste les montres/téléphones connectés
#
# À lancer pendant que l'app tourne sur la montre : les traces disent qui a
# envoyé quoi, et si l'autre côté a reçu.

param(
    [switch]$Suivre,
    [switch]$Sources,
    [switch]$Installer
)

$ErrorActionPreference = 'Continue'
$racine = $PSScriptRoot

function Trouver-Adb {
    $c = (Get-Command adb -ErrorAction SilentlyContinue).Source
    if (-not $c) { $c = 'C:\platform-tools\adb.exe' }
    if (-not (Test-Path $c)) { throw "adb introuvable (ni dans le PATH ni dans C:\platform-tools)." }
    return $c
}
$adb = Trouver-Adb

Write-Host "=== Appareils ===" -ForegroundColor Cyan
$lignes = & $adb devices -l | Select-Object -Skip 1 | Where-Object { $_ -match '\S' }
if (-not $lignes) {
    Write-Host "Aucun appareil. Branche le téléphone en USB et/ou fais 'adb connect <IP>:5555' pour la montre." -ForegroundColor Yellow
    return
}
$appareils = @()
foreach ($l in $lignes) {
    $id = ($l -split '\s+')[0]
    $modele = if ($l -match 'model:(\S+)') { $matches[1] } else { '?' }
    $description = if ($l -match 'device\s+product') { 'connecté' } else { 'NON AUTORISE' }
    $type = if ($l -match 'watch|Watch|WATCH') { 'montre' } else { 'téléphone' }
    $appareils += [pscustomobject]@{ Id = $id; Modele = $modele; Type = $type; Etat = $description }
    Write-Host ("  {0}  {1}  {2}  {3}" -f $id, $modele, $type, $description)
}

if ($Sources) { return }

if ($Installer) {
    Write-Host ""
    Write-Host "=== Installation ===" -ForegroundColor Cyan
    foreach ($a in $appareils) {
        if ($a.Etat -ne 'connecté') { continue }
        $apk = if ($a.Type -eq 'montre') {
            Join-Path $racine 'wear\build\outputs\apk\debug\wear-debug.apk'
        } else {
            Join-Path $racine 'mobile\build\outputs\apk\debug\mobile-debug.apk'
        }
        Write-Host "  $($a.Id) [$($a.Type)] <- $(Split-Path $apk -Leaf)"
        & $adb -s $a.Id install -r $apk | Select-Object -Last 2
    }
}

# Motifs de trace : nos propres balises + le service système du Data Layer
$motif = 'BatteryService|CollecteService|Capteurs|EtatPartage|' +
         'Wearable|DataLayer|MessageClient|NodeClient|CapabilityClient|' +
         'AndroidRuntime|FATAL'

# La montre peut être listée deux fois (USB/Wi-Fi direct et transport TLS) :
# on ne garde qu'une entrée par numéro de série, en préférant l'IP (plus stable).
$vus = @{}
$filtres = @()
foreach ($a in $appareils) {
    if ($a.Etat -ne 'connecté') { continue }
    $cle = "$($a.Type)|$($a.Modele)"
    if ($vus.ContainsKey($cle)) {
        # on remplace si la nouvelle entrée est une IP (transport plus fiable)
        if ($a.Id -match '^\d+\.\d+\.\d+\.\d+') {
            $filtres = $filtres | Where-Object { $_ -ne $vus[$cle] }
        } else {
            continue
        }
    }
    $vus[$cle] = $a.Id
    $filtres += $a.Id
}

Write-Host ""
Write-Host "=== Vérifications rapides ===" -ForegroundColor Cyan
foreach ($a in $appareils) {
    if ($a.Etat -ne 'connecté') { continue }
    $pkg = if ($a.Type -eq 'montre') { 'com.bodybattery.wear' } else { 'com.bodybattery' }
    $installe = & $adb -s $a.Id shell pm list packages $pkg 2>$null
    Write-Host "  $($a.Id) [$($a.Type)] : $installe"
    $etat = & $adb -s $a.Id shell dumpsys activity services $pkg 2>$null |
        Select-String -Pattern 'isForeground|ServiceRecord' | Select-Object -First 2
    foreach ($e in $etat) { Write-Host "      $($e.Line.Trim())" -ForegroundColor DarkGray }
}

Write-Host ""
Write-Host "Appareils utilisés pour les traces : $($filtres -join ', ')" -ForegroundColor Gray
Write-Host ""

if ($Suivre) {
    Write-Host "=== Traces en direct (Ctrl+C pour arrêter) ===" -ForegroundColor Cyan
    Write-Host "Démarre la mesure sur la montre. Garde l'app ouverte sur le téléphone." -ForegroundColor Gray
    Write-Host ""
    # Un processus adb par appareil : c'est ce qui évite l'erreur
    # « more than one device/emulator ».
    $jobs = @()
    foreach ($id in $filtres) {
        $jobs += Start-Job -ScriptBlock {
            param($adb, $id)
            & $adb -s $id logcat -v time -s BatteryService:V CollecteService:V Capteurs:V EtatPartage:V
        } -ArgumentList $adb, $id
    }
    try {
        while ($true) {
            foreach ($j in $jobs) {
                Receive-Job -Job $j
            }
            Start-Sleep -Milliseconds 400
        }
    } finally {
        $jobs | Stop-Job -ErrorAction SilentlyContinue
        $jobs | Remove-Job -Force -ErrorAction SilentlyContinue
    }
} else {
    Write-Host "=== Dernières traces (200 lignes) ===" -ForegroundColor Cyan
    foreach ($id in $filtres) {
        Write-Host "--- $id ---" -ForegroundColor Yellow
        & $adb -s $id logcat -d -v time -t 200 | Select-String -Pattern $motif |
            Select-Object -Last 25 | ForEach-Object { $_.Line }
    }
    Write-Host ""
    Write-Host "Pour suivre en direct : .\diagnostic.ps1 -Suivre" -ForegroundColor Gray
}
