# Builds both APKs (and runs the engine tests).
#
#   .\build.ps1            -> tests + debug APKs
#   .\build.ps1 -Tests     -> tests only
#   .\build.ps1 -Install   -> build, then install on the connected devices
#
# The script locates the Android Studio JDK and the machine's Gradle by itself:
# no wrapper and no environment variable needed.

param(
    [switch]$Tests,
    [switch]$Install,
    [switch]$Clean
)

$ErrorActionPreference = 'Continue'
$root = $PSScriptRoot

function Find-Java {
    $candidates = @(
        (Join-Path $env:ProgramFiles 'Android\Android Studio\jbr'),
        (Join-Path $env:LOCALAPPDATA 'Programs\Android Studio\jbr'),
        $env:JAVA_HOME
    ) | Where-Object { $_ -and (Test-Path (Join-Path $_ 'bin\java.exe')) }
    if (-not $candidates) {
        throw "No JDK found. Install Android Studio (it ships the JDK)."
    }
    return @($candidates)[0]
}

function Find-Gradle {
    # 1) a Gradle from the wrapper cache, 2) a Gradle on the PATH
    $cache = Join-Path $env:USERPROFILE '.gradle\wrapper\dists'
    if (Test-Path $cache) {
        $g = Get-ChildItem $cache -Recurse -Filter 'gradle.bat' -ErrorAction SilentlyContinue |
            Sort-Object FullName -Descending | Select-Object -First 1
        if ($g) { return $g.FullName }
    }
    $cmd = Get-Command gradle -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    throw "Gradle not found. Open the project in Android Studio once, or install Gradle."
}

$java = Find-Java
$gradle = Find-Gradle
$env:JAVA_HOME = $java

Write-Host "JDK    : $java" -ForegroundColor DarkGray
Write-Host "Gradle : $gradle" -ForegroundColor DarkGray

$tasks = @()
if ($Clean) { $tasks += 'clean' }
$tasks += ':core:test'
if (-not $Tests) {
    $tasks += ':mobile:assembleDebug'
    $tasks += ':wear:assembleDebug'
}

& $gradle @tasks --console=plain 2>&1 | ForEach-Object { "$_" }
if ($LASTEXITCODE -ne 0) { throw "Build failed (exit code $LASTEXITCODE)." }

$apkMobile = Join-Path $root 'mobile\build\outputs\apk\debug\mobile-debug.apk'
$apkWear = Join-Path $root 'wear\build\outputs\apk\debug\wear-debug.apk'

if (-not $Tests) {
    Write-Host ""
    Write-Host "APKs produced:" -ForegroundColor Green
    foreach ($a in @($apkMobile, $apkWear)) {
        if (Test-Path $a) {
            $size = [math]::Round((Get-Item $a).Length / 1MB, 2)
            Write-Host ("  {0}  ({1} MB)" -f $a, $size)
        }
    }
}

if ($Install) {
    $adb = (Get-Command adb -ErrorAction SilentlyContinue).Source
    if (-not $adb) { $adb = 'C:\platform-tools\adb.exe' }
    if (-not (Test-Path $adb)) { throw "adb not found." }

    $devices = & $adb devices | Select-String 'device$' | ForEach-Object { ($_ -split '\s+')[0] }
    if (-not $devices) { throw "No device connected (adb devices is empty)." }

    Write-Host ""
    Write-Host "Devices detected: $($devices -join ', ')" -ForegroundColor Cyan
    foreach ($d in $devices) {
        # the watch needs the wear APK, the phone needs the mobile APK
        $info = & $adb -s $d shell getprop ro.build.characteristics 2>$null
        if ($info -match 'watch') {
            Write-Host "  $d -> watch: installing wear-debug.apk"
            & $adb -s $d install -r $apkWear | Select-Object -Last 1

            # On the watch, Health Services permissions must be granted
            # explicitly: without them heart rate is refused with
            # "Missing permissions: READ_HEART_RATE".
            foreach ($perm in @(
                'android.permission.health.READ_HEART_RATE',
                'android.permission.BODY_SENSORS',
                'android.permission.BODY_SENSORS_BACKGROUND',
                'android.permission.ACTIVITY_RECOGNITION'
            )) {
                & $adb -s $d shell pm grant com.bodybattery.wear $perm 2>&1 | Out-Null
            }
            Write-Host "      Health Services permissions granted" -ForegroundColor DarkGray
        } else {
            Write-Host "  $d -> phone: installing mobile-debug.apk"
            & $adb -s $d install -r $apkMobile | Select-Object -Last 1
        }
    }
    Write-Host ""
    Write-Host "Open Body Battery on the phone, then on the watch." -ForegroundColor Green
    Write-Host "On the watch, tap Start measuring." -ForegroundColor Green
    Write-Host ""
    Write-Host "The phone app shows the address of its local server: that is the" -ForegroundColor Gray
    Write-Host "address the watch targets, discovered automatically over DNS-SD." -ForegroundColor Gray
}