# AGENTS.md

Rules for any agent (DeepSeek Harness, Claude, or a human) working on this
repository. DSH loads `AGENTS.md` and `CLAUDE.md` from the project root; keep
this file as the single source of truth and do not duplicate its rules in
`CLAUDE.md`.

## 1. What this project is

**Body Battery**: a 0-100 % body-battery estimate computed on the phone from a
Wear OS watch. The gauge drains with movement and cardiac strain, and recharges
during sleep. The watch measures and sends; the phone computes and displays.

Read `README.md` before changing the model or the watch/phone protocol. It
documents the algorithm, the transports and the known limitations.

## 2. Layout

| Path | Role |
|---|---|
| `core/` | Pure Kotlin: the model, the protocol, the persisted state. **No Android dependency.** Tested on its own. |
| `mobile/` | Phone app (`com.bodybattery`): foreground service, RFCOMM server, UI, journal. |
| `wear/` | Watch app (`com.bodybattery.wear`): sensors, collection service, RFCOMM client, UI. |
| `README.md` | Architecture, model, build/install, tuning. Keep it true when behaviour changes. |
| `diagnostic.ps1` / `diagnostic.sh` | Device state and useful logcat, for support. |
| `build.ps1` | Windows build/test/install script (finds JDK and Gradle itself). |

## 3. Build and test

There is **no Gradle wrapper** in this repository (`.gitignore` whitelists only
`gradle-wrapper.properties`). Do not commit a generated wrapper without being
asked.

Windows:

```powershell
.\build.ps1            # tests + both debug APKs
.\build.ps1 -Tests     # tests only
.\build.ps1 -Install   # build, install, grant watch permissions
```

Linux/macOS (what CI-less agents use):

```sh
export JAVA_HOME=/path/to/jdk-21
export PATH="$JAVA_HOME/bin:$PATH"
printf 'sdk.dir=%s\n' "$HOME/Android/Sdk" > local.properties   # gitignored
gradle :core:test :wear:assembleDebug :mobile:assembleDebug
```

Versions: AGP 9.0.1, Kotlin 2.2.20, JDK 21 (`jvmToolchain(21)`), `compileSdk` 36,
`minSdk` 30, Gradle 9.1.0.

**Before every push:** `gradle :core:test` must pass (currently 35 tests). If you
touch the model, add a test; if you fix a bug found in the journal, replay the
real data in a test where practical.

## 4. Run and deploy

```sh
adb devices -l                     # phone SM-S928B, watch SM-L300 in this setup
adb -s <PHONE> install -r mobile/build/outputs/apk/debug/mobile-debug.apk
adb -s <WATCH> install -r wear/build/outputs/apk/debug/wear-debug.apk
```

- `install -r` keeps app data **only if the signing key matches**. A local debug
  build normally has a different key from the machine that built the installed
  APK: then back up first, uninstall, install, and restore.
- Before uninstalling, back up the phone's `files/journal.jsonl`,
  `files/body_battery_state.json` and `shared_prefs/body_battery.xml` with
  `adb shell run-as com.bodybattery ...` and restore them afterwards.
- The watch needs runtime permissions after a fresh install:
  `android.permission.health.READ_HEART_RATE`, `BODY_SENSORS`,
  `ACTIVITY_RECOGNITION`, `POST_NOTIFICATIONS`, `BLUETOOTH_CONNECT`,
  `BLUETOOTH_SCAN`.
- Services are started by opening each app, never assumed to be running. Verify
  with `dumpsys activity services`.

## 5. Commits and pushes

- **Commit after every coherent change, and push to `origin main`.** One
  logical change per commit; do not leave a finished fix uncommitted.
- `git pull --rebase` (or `--ff-only`) before pushing. **Never** `git push
  --force` to `main`, and never rewrite pushed history.
- Commit messages: a short imperative subject, then a body that explains the
  cause, the fix and how it was verified — the existing log is the model to
  follow (see `git log`).
- Commit source, tests and documentation that belong to the change. Do not
  commit build outputs, generated files or editor state.
- Do not bump `versionCode`/`versionName`, rename modules, or add dependencies
  without being asked.

## 6. Secrets — never commit them

**Hard rule: no API key, token, password, private key or personal secret ever
enters this repository or its history.**

- Keep secrets in environment variables, the OS keyring, or a gitignored local
  file. `gh auth` / `git credential` already store the GitHub token securely —
  never paste it into a file, a commit message, a log line or a chat.
- A value that must stay local goes in a file listed in `.gitignore`
  (`.env`, `local.properties`, `keystore.properties`, `secrets.properties`,
  `AGENTS.local.md`, ...). Add the pattern to `.gitignore` **in the same change**
  that introduces the need.
- Never commit: `.env*`, `*.keystore`, `*.jks`, `keystore.properties`,
  `secrets.properties`, `google-services.json`, service-account JSON, `*.pem`,
  `*.p12`, `*.key`, `local.properties`, `.dsh/`, `AGENTS.local.md`,
  `CLAUDE.local.md`.
- Before each commit, check the staged diff:

  ```sh
  git diff --cached --name-only
  git diff --cached | grep -nEi '(api[_-]?key|secret|token|passwd|password|BEGIN [A-Z ]*PRIVATE KEY)'
  ```

  If the second command matches something that is not an obvious placeholder,
  unstage it and investigate. A secret that reached a commit must be treated as
  compromised and rotated; deleting the file in a later commit is not enough.

## 7. Model invariants — do not break them

The model is deliberately calibration-free and must stay that way. The tests
encode these properties; do not weaken a test to make a change pass.

- Default settings contain **no personal value**. Max heart rate comes from age;
  resting heart rate is **learned** as the physiological minimum.
- Strain never uses the acceleration **mean** (gravity ≈ 9.8 m/s² saturates it);
  it uses the standard deviation.
- Sleep is inferred, not read: Wear OS exposes no sleep stages and no HRV.
  - calm time is **accumulated**; a turn-over must not reset it;
  - the waking heart-rate limit is **relative to the learned resting rate**
    (`sleepHeartRateMargin`). Never reintroduce an absolute threshold around
    62 bpm: a sleeping adult runs at 57-72 and the night would never open;
  - a waking needs a strong movement, three moving readings in a row, or a
    sustained heart-rate rise — not one sample;
  - one off-wrist reading must not close a night (the availability flag flaps);
    `offWristGraceReadings` consecutive ones do.
- The integration gap cap (`maxIntegrationGapMin`) must stay above the watch's
  real cadence: the watch dozes and sends every 9-36 min at night.
- Watch battery is a hard constraint, not an afterthought: no permanent
  wake lock, accelerometer in bursts only, bounded and backed-off Bluetooth
  reconnections, throttled notifications and queue writes. `BluetoothSocket
  .connect()` has no timeout — always bound it.

## 8. Conventions

- Code, comments, commit messages and documentation: **English**. User-facing
  strings: `values/` (English) and `values-fr/` (French); add every string to
  both files.
- `core/` must stay free of Android imports so `:core:test` runs on a plain JVM.
- Some legacy French identifiers remain (`couleurNiveau`, `appliquerTheme`,
  ...). Do not rename them gratuitously; rename only when touching that code for
  another reason, and keep the diff focused.
- Draw the UI in code where the project already does (`BatteryView`), with
  Material 3 attributes elsewhere; do not hard-code colours in layouts.
- Persisted state and protocol JSON are a compatibility surface: additive
  fields only, with defaults on read.

## 9. Debugging

- The **in-app journal** is the first source of truth: Settings → journal, plain
  and raw; the raw file is `files/journal.jsonl` on the phone
  (`adb shell run-as com.bodybattery cat files/journal.jsonl`). It contains every
  reading with `hr`, `act`, `worn`, `level`, `strain`, `phase` and the sleep
  decisions.
- Logcat tags: `Journal`, `BatteryService`, `BluetoothBridge` (phone);
  `CollectionService`, `BluetoothChannel`, `Sensors` (watch).
- Reproduce with real journal data before guessing; the replay test in
  `SleepDetectionTest` is the pattern to follow.

## 10. Do not

- Do not commit or push secrets, build outputs, `local.properties`, `.dsh/`, or
  local instruction overlays.
- Do not force-push `main` or rewrite published history.
- Do not leave a change uncommitted or unpushed at the end of a task.
- Do not weaken or delete a test to hide a regression; fix the cause.
- Do not silently change the model's constants, the protocol JSON, or the
  persisted state format.
- Do not reset or wipe device data without backing it up first.
- Do not add network permissions or services that are not needed: the app is
  Bluetooth-only and offline by design.