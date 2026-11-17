# Watch -> phone link diagnostics.
#
#   .\diagnostic.ps1                 -> device state + recent logs
#   .\diagnostic.ps1 -Follow         -> follow logs live (Ctrl+C to stop)
#   .\diagnostic.ps1 -List           -> list connected watches/phones
#   .\diagnostic.ps1 -Install        -> install the APKs on the connected devices
#
# Run it while the app is running on the watch: the logs show who sent what, and
# whether the other side received it.

param(
    [switch]$Follow,
    [switch]$List,
    [switch]$Install
)

$ErrorActionPreference = 'Continue'
$root = $PSScriptRoot

function Find-Adb {
    $c = (Get-Command adb -ErrorAction SilentlyContinue).Source
    if (-not $c) { $c = 'C:\platform-tools\adb.exe' }
    if (-not (Test-Path $c)) { throw "adb not found (neither on PATH nor in C:\platform-tools)." }
    return $c
}
$adb = Find-Adb

Write-Host "=== Devices ===" -ForegroundColor Cyan
$lines = & $adb devices -l | Select-Object -Skip 1 | Where-Object { $_ -match '\S' }
if (-not $lines) {
    Write-Host "No device. Connect the phone over USB and/or run 'adb connect <IP>:5555' for the watch." -ForegroundColor Yellow
    return
}
$devices = @()
foreach ($l in $lines) {
    $id = ($l -split '\s+')[0]
    $model = if ($l -match 'model:(\S+)') { $matches[1] } else { '?' }
    $description = if ($l -match 'device\s+product') { 'connected' } else { 'NOT AUTHORISED' }
    $kind = if ($l -match 'watch|Watch|WATCH') { 'watch' } else { 'phone' }
    $devices += [pscustomobject]@{ Id = $id; Model = $model; Kind = $kind; State = $description }
    Write-Host ("  {0}  {1}  {2}  {3}" -f $id, $model, $kind, $description)
}

if ($List) { return }

if ($Install) {
    Write-Host ""
    Write-Host "=== Installation ===" -ForegroundColor Cyan
    foreach ($d in $devices) {
        if ($d.State -ne 'connected') { continue }
        $apk = if ($d.Kind -eq 'watch') {
            Join-Path $root 'wear\build\outputs\apk\debug\wear-debug.apk'
        } else {
            Join-Path $root 'mobile\build\outputs\apk\debug\mobile-debug.apk'
        }
        Write-Host "  $($d.Id) [$($d.Kind)] <- $(Split-Path $apk -Leaf)"
        & $adb -s $d.Id install -r $apk | Select-Object -Last 2
    }
}

# Log patterns: our own tags plus the system Data Layer services.
$pattern = 'BatteryService|MeasurementServer|NsdAdvertiser|SharedState|' +
           'CollectionService|Sensors|PhoneDiscovery|WatchState|' +
           'Wearable|DataLayer|MessageClient|NodeClient|CapabilityClient|' +
           'AndroidRuntime|FATAL'

# The watch may be listed twice (direct USB/Wi-Fi and TLS transport): keep one
# entry per type and model, preferring the IP (more stable).
$seen = @{}
$filters = @()
foreach ($d in $devices) {
    if ($d.State -ne 'connected') { continue }
    $key = "$($d.Kind)|$($d.Model)"
    if ($seen.ContainsKey($key)) {
        # replace if the new entry is an IP (more reliable transport)
        if ($d.Id -match '^\d+\.\d+\.\d+\.\d+') {
            $filters = $filters | Where-Object { $_ -ne $seen[$key] }
        } else {
            continue
        }
    }
    $seen[$key] = $d.Id
    $filters += $d.Id
}

Write-Host ""
Write-Host "=== Quick checks ===" -ForegroundColor Cyan
foreach ($d in $devices) {
    if ($d.State -ne 'connected') { continue }
    $pkg = if ($d.Kind -eq 'watch') { 'com.bodybattery.wear' } else { 'com.bodybattery' }
    $installed = & $adb -s $d.Id shell pm list packages $pkg 2>$null
    Write-Host "  $($d.Id) [$($d.Kind)] : $installed"
    $serviceState = & $adb -s $d.Id shell dumpsys activity services $pkg 2>$null |
        Select-String -Pattern 'isForeground|ServiceRecord' | Select-Object -First 2
    foreach ($s in $serviceState) { Write-Host "      $($s.Line.Trim())" -ForegroundColor DarkGray }
}

Write-Host ""
Write-Host "Devices used for logs: $($filters -join ', ')" -ForegroundColor Gray
Write-Host ""

if ($Follow) {
    Write-Host "=== Live logs (Ctrl+C to stop) ===" -ForegroundColor Cyan
    Write-Host "Start measuring on the watch. Keep the app open on the phone." -ForegroundColor Gray
    Write-Host ""
    # One adb process per device: this avoids the
    # "more than one device/emulator" error.
    $jobs = @()
    foreach ($id in $filters) {
        $jobs += Start-Job -ScriptBlock {
            param($adb, $id)
            & $adb -s $id logcat -v time -s BatteryService:V MeasurementServer:V NsdAdvertiser:V SharedState:V CollectionService:V Sensors:V PhoneDiscovery:V WatchState:V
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
    Write-Host "=== Recent logs (200 lines) ===" -ForegroundColor Cyan
    foreach ($id in $filters) {
        Write-Host "--- $id ---" -ForegroundColor Yellow
        & $adb -s $id logcat -d -v time -t 300 | Select-String -Pattern $pattern |
            Select-Object -Last 25 | ForEach-Object { $_.Line }
    }
    Write-Host ""
    Write-Host "To follow live: .\diagnostic.ps1 -Follow" -ForegroundColor Gray
}