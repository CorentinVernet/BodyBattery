# Compile les deux APK (et lance les tests du moteur).
#
#   .\build.ps1            -> tests + APK debug
#   .\build.ps1 -Tests     -> tests seulement
#   .\build.ps1 -Install   -> compile puis installe sur les appareils connectés
#
# Le script retrouve seul le JDK d'Android Studio et le Gradle présent sur la
# machine : pas besoin de wrapper ni de variable d'environnement.

param(
    [switch]$Tests,
    [switch]$Install,
    [switch]$Clean
)

$ErrorActionPreference = 'Continue'
$racine = $PSScriptRoot

function Trouver-Java {
    $candidats = @(
        (Join-Path $env:ProgramFiles 'Android\Android Studio\jbr'),
        (Join-Path $env:LOCALAPPDATA 'Programs\Android Studio\jbr'),
        $env:JAVA_HOME
    ) | Where-Object { $_ -and (Test-Path (Join-Path $_ 'bin\java.exe')) }
    if (-not $candidats) {
        throw "Aucun JDK trouvé. Installe Android Studio (il fournit le JDK)."
    }
    return @($candidats)[0]
}

function Trouver-Gradle {
    # 1) un Gradle du cache de wrapper, 2) un Gradle dans le PATH
    $cache = Join-Path $env:USERPROFILE '.gradle\wrapper\dists'
    if (Test-Path $cache) {
        $g = Get-ChildItem $cache -Recurse -Filter 'gradle.bat' -ErrorAction SilentlyContinue |
            Sort-Object FullName -Descending | Select-Object -First 1
        if ($g) { return $g.FullName }
    }
    $cmd = Get-Command gradle -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    throw "Gradle introuvable. Ouvre le projet dans Android Studio une fois, ou installe Gradle."
}

$java = Trouver-Java
$gradle = Trouver-Gradle
$env:JAVA_HOME = $java

Write-Host "JDK    : $java" -ForegroundColor DarkGray
Write-Host "Gradle : $gradle" -ForegroundColor DarkGray

$taches = @()
if ($Clean) { $taches += 'clean' }
$taches += ':core:test'
if (-not $Tests) {
    $taches += ':mobile:assembleDebug'
    $taches += ':wear:assembleDebug'
}

& $gradle @taches --console=plain 2>&1 | ForEach-Object { "$_" }
if ($LASTEXITCODE -ne 0) { throw "La compilation a échoué (code $LASTEXITCODE)." }

$apkMobile = Join-Path $racine 'mobile\build\outputs\apk\debug\mobile-debug.apk'
$apkWear = Join-Path $racine 'wear\build\outputs\apk\debug\wear-debug.apk'

if (-not $Tests) {
    Write-Host ""
    Write-Host "APK produits :" -ForegroundColor Green
    foreach ($a in @($apkMobile, $apkWear)) {
        if (Test-Path $a) {
            $taille = [math]::Round((Get-Item $a).Length / 1MB, 2)
            Write-Host ("  {0}  ({1} Mo)" -f $a, $taille)
        }
    }
}

if ($Install) {
    $adb = (Get-Command adb -ErrorAction SilentlyContinue).Source
    if (-not $adb) { $adb = 'C:\platform-tools\adb.exe' }
    if (-not (Test-Path $adb)) { throw "adb introuvable." }

    $appareils = & $adb devices | Select-String 'device$' | ForEach-Object { ($_ -split '\s+')[0] }
    if (-not $appareils) { throw "Aucun appareil connecté (adb devices est vide)." }

    Write-Host ""
    Write-Host "Appareils détectés : $($appareils -join ', ')" -ForegroundColor Cyan
    foreach ($d in $appareils) {
        # la montre a besoin de l'APK wear, le téléphone de l'APK mobile
        $infos = & $adb -s $d shell getprop ro.build.characteristics 2>$null
        if ($infos -match 'watch') {
            Write-Host "  $d -> montre : installation de wear-debug.apk"
            & $adb -s $d install -r $apkWear | Select-Object -Last 1

            # Sur la montre, les permissions Health Services doivent être
            # accordées explicitement : sans elles la fréquence cardiaque est
            # refusée avec « Missing permissions: READ_HEART_RATE ».
            foreach ($perm in @(
                'android.permission.health.READ_HEART_RATE',
                'android.permission.BODY_SENSORS',
                'android.permission.BODY_SENSORS_BACKGROUND',
                'android.permission.ACTIVITY_RECOGNITION'
            )) {
                & $adb -s $d shell pm grant com.bodybattery.wear $perm 2>&1 | Out-Null
            }
            Write-Host "      permissions Health Services accordées" -ForegroundColor DarkGray
        } else {
            Write-Host "  $d -> téléphone : installation de mobile-debug.apk"
            & $adb -s $d install -r $apkMobile | Select-Object -Last 1
        }
    }
    Write-Host ""
    Write-Host "Ouvre « Body Battery » sur le téléphone, puis sur la montre." -ForegroundColor Green
    Write-Host "Sur la montre, appuie sur « Démarrer la mesure »." -ForegroundColor Green
    Write-Host ""
    Write-Host "L'app téléphone affiche l'adresse de son serveur local : c'est celle" -ForegroundColor Gray
    Write-Host "que la montre doit viser (voir ADRESSE_PAR_DEFAUT dans CollecteService)." -ForegroundColor Gray
}
