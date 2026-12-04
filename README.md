# Body Battery

A **0-100 % body battery** estimated from a Wear OS watch, shown on the watch and
on the phone.

The idea: the gauge **drains** while the body works (movement, cardiac strain)
and **recharges** while it recovers (sleep). The computation runs on the phone;
the watch only measures and transmits.

No personal data is required: maximum heart rate is estimated from age and
resting heart rate is **learned** from the readings. The app is usable straight
after installation, with no configuration.

| Phone | Watch |
|---|---|
| Battery, state, last night, today's balance, journal, settings | Battery, state, watch battery, start/stop, settings |

---

## Contents

- [Architecture](#architecture)
- [The model](#the-model)
- [Watch ↔ phone communication](#watch--phone-communication)
- [What the watch can measure](#what-the-watch-can-measure)
- [Watch battery usage](#watch-battery-usage)
- [Interface](#interface)
- [History, export and backup](#history-export-and-backup)
- [Setting up the Google Cloud project](#setting-up-the-google-cloud-project)
- [Building](#building)
- [Installing](#installing)
- [Tuning the gauge](#tuning-the-gauge)
- [Privacy and security](#privacy-and-security)
- [Known limitations](#known-limitations)

---

## Architecture

```
.
├── core/        algorithm + protocol — pure Kotlin, no Android, unit-tested
│   ├── Settings.kt              every tunable constant of the model
│   ├── BodyBatteryEngine.kt     charge/drain integration, night application, quality
│   ├── SleepTracker.kt          night detection run on the watch
│   ├── Reading.kt               the packet exchanged + the exposed state
│   └── Protocol.kt              JSON serialisation + the Bluetooth service UUID
├── mobile/      phone app
│   ├── MainActivity.kt          main screen (gauge, state, night, daily balance)
│   ├── BatteryService.kt        foreground service, watchdog, notification
│   ├── BluetoothBridge.kt       RFCOMM server (readings and night reports)
│   ├── SharedState.kt           shared state, persisted to disk
│   ├── HistoryStore.kt          the curve and the nights, appended to disk
│   ├── Backup.kt                one JSON document: export, import, cloud copy
│   ├── Journal.kt               plain and raw journal
│   ├── Preferences.kt           profile, theme, language
│   ├── BootReceiver.kt          restarts the service after a reboot
│   ├── KeepAliveReceiver.kt     restarts the service if the system kills it
│   ├── drive/                   optional Google Drive copy (auth, REST, backup)
│   └── ui/                      BatteryView, TrendChartView, SettingsActivity,
│                                JournalActivity, HistoryActivity, DriveSettingsActivity
└── wear/        watch app
    ├── CollectionService.kt     cadence, night detection, on-disk queue, sending
    ├── Sensors.kt               Health Services + accelerometer bursts
    ├── BluetoothChannel.kt      RFCOMM client towards the phone
    ├── WatchActivity.kt         watch screen
    ├── WearSettingsActivity.kt  watch settings: battery saver, link with the phone
    ├── WatchPreferences.kt      the watch's own options
    ├── WearBatteryView.kt       battery for a round screen
    ├── WatchState.kt            state received from the phone
    └── WearBootReceiver.kt      restarts collection after a reboot
```

The `:core` module has no Android dependency: it is tested on its own with
`gradle :core:test`. That makes the model changeable without a device.

---

## The model

For every reading, the engine computes two flows and integrates them over the
time elapsed since the previous reading:

```
strain   = max( movement , heart ) × HRV_modulation    (0-100)
drain    = drainPerHour × strain / referenceStrain
recharge = asleep ? sleepCharge × early_night × quality
                  : passive_late_evening_rest
level   += (recharge − drain) × duration
```

- **Movement strain is a standard deviation of acceleration**, never a mean: a
  still watch reads about 9.8 m/s² (gravity) and would saturate strain
  permanently. Walking is around 1.5 m/s².
- **Heart strain** is the heart-rate reserve used, relative to the learned resting
  rate.
- There is a small floor of strain (basal metabolism), so the gauge drains slowly
  even at rest.
- **Passive recharge** only exists in the late evening and only at rest. It is
  marginal on purpose: real recharge is sleep.
- The time base is the **phone clock**; the watch clock is not used, so its drift
  cannot distort the integration. The elapsed time of one step is capped at
  30 minutes (see [Known limitations](#known-limitations)).
- HRV and skin temperature are supported by the model but **never provided by
  Wear OS**, so they stay neutral.

### How the night is detected

Wear OS exposes neither sleep stages nor skin temperature, so the night is
inferred from movement and heart rate. It is inferred **on the watch**, the
device that measures it, and reported to the phone **once, at waking**, as one
message. The phone does not guess sleep from the stream any more: it applies the
reported night (`BodyBatteryEngine.applyNight`). That is what makes the displayed
duration the real one, instead of the hour the streamed detection used to keep.

The watch-side rules (`SleepTracker`):

- **calm is accumulated** for the onset. A real sleeper turns over every twenty
  minutes; a turn-over neither adds nor resets the calm, only a strong movement
  (walking pace) resets it;
- **entering sleep** needs 30 minutes of accumulated calm, a recent real
  heart-rate sample, and a heart rate below the limit derived from the learned
  resting rate (never below 70 bpm). The night starts when the calm started;
- **waking** needs a clear signal: a **single walking burst** (activity ≥ 3, which
  no sleeper produces), two strong movements in a row, three strong movements
  within half an hour, a heart rate that stays elevated for ten minutes, a watch
  removed for twenty minutes, or the sixteen-hour cap. A turn-over (activity
  0.2-0.9) is not a waking.

  The single-burst rule matters: at night Doze stretches the watch's timer, so a
  pair of readings ten minutes apart may never happen. One real morning had
  walking bursts at 06:37, 07:05 and 07:59, and the night was closed only at
  10:26 — because the two-in-a-row rule waited for readings 10 minutes apart.
  Those four hours were spent at 0 %, since the recharge only lands at waking;
- at waking the watch sends the night report and keeps it on disk until the
  phone acknowledges it. The night **ends when the waking signal started**, not
  when it was detected: the watch dozes, so the sample that makes a rule fire can
  be half an hour after the movement that started it. Each rule reports its own
  signal's beginning — the first of the two strong movements, the start of the
  heart-rate rise, the removal from the wrist — and the report is sent at once,
  without waiting for the next sync.
- **A person awake but lying still cannot be told from a sleeper**: no movement,
  no heart-rate rise above the waking limit (resting + 22 bpm). The night then
  runs until the first real movement, which is why the journal records the start
  and the end of every night, and the activity range of each batch.

While asleep the watch keeps sampling but slows down: a burst and a send every
five minutes instead of every three and thirty seconds.

`SleepTrackerTest` replays a real recorded night through the watch detector
(relative offsets only, no date and no clock hour). `NightReportTest` checks that
the phone applies a reported night and records its duration.

### Sleep quality and the nightly ceiling

Quality is a number between 0.30 and 1. It combines **duration (55 %)**, **HRV
(30 %)** and **skin temperature (15 %)**; since the last two are unavailable on
Wear OS they stay neutral, and in practice quality follows the duration of the
night. It acts in two ways:

- on the **rate** of recharge;
- on the **ceiling** reachable during the night (`quality × 100`, bounded by
  `minNightCeiling`).

Without that ceiling, a long enough night always saturated at 100 and the gauge
stopped telling a good night from a bad one. That was the flaw of the first
version. Indicative levels on waking, starting from 30 %:

| Night | Level on waking |
|---|---|
| 9 h, good recovery | ~97 % |
| 8 h | ~89 % |
| 7 h | ~80 % |
| 6 h | ~72 % |
| 5 h | ~64 % |
| 4 h | ~56 % |
| 3 h | ~48 % |

`SleepQualityTest` checks that a full night ends close to 100 % and that shorter
nights end lower.

### No calibration is needed

The app works from the first launch, without anyone knowing their own numbers:

| Quantity | Without configuration | If the person enters it |
|---|---|---|
| Max heart rate | estimated with `220 − age` | used as given |
| Resting heart rate | **learned** from the readings (lowest value seen: fast fall, near-zero rise, bounded 38-90) | pinned value |

Age itself has a neutral default. `AutoCalibrationTest` locks this property down:
the default settings contain **no** personal value, resting heart rate is
learned, an outlying reading (sensor dropping out) is ignored, and the gauge
stays usable both at rest and during effort with no calibration at all.

---

## Watch ↔ phone communication

**Bluetooth only, and deliberately so.**

A Wear OS watch has three possible links to its phone: the *Data Layer* (Play
Services), Wi-Fi on the local network, and a plain Bluetooth socket. This project
uses the third one, because the other two kept failing in real use:

- the **Data Layer** does not deliver on this device pair at all
  (`W/WearableService: Failed to deliver message to AppKey[...]`, and no data
  item ever reaches the phone);
- **Wi-Fi** only works while both devices share a network, which stops being true
  as soon as you leave home, travel, or change network — and corporate networks
  usually block the multicast DNS-SD relies on.

The watch and the phone are paired at the system level, so an RFCOMM socket
between them works everywhere the Wear connection works, on any network, with
the phone on mobile data, and without Play Services. Wi-Fi, HTTP and the Data
Layer were removed from the project.

```
watch ──reading (JSON, one line)────────────> phone : RFCOMM socket
      ──night report (JSON, one line, once)──>
      <──gauge state (JSON, one line)─────────
```

- `BluetoothBridge` (phone) listens once, for the lifetime of the service, on a
  fixed service UUID (secure RFCOMM). It must not be closed between sessions:
  closing it made the watch's next connection fail with *"socket might closed or
  timeout"*, which is what silently broke a whole night.
- `BluetoothChannel` (watch) keeps the socket open between sends and remembers
  the device that accepted the last connection. Bluetooth is already up for the
  Wear connection, so a line costs almost nothing; only the read needs a
  watchdog, since a Bluetooth socket has no `SO_TIMEOUT`. A failed or silent link
  is retried with an exponential back-off (30 s to 10 min) and a bounded 8 s
  `connect()`: paging a phone that is out of range all night is what emptied a
  charged watch in one night.
- Every reading is acknowledged with the current state, so the watch displays the
  same gauge as the phone.
- A **night is one message**, sent at waking: `{ "type": "sleep", "start": ...,
  "end": ..., "durationMin": ..., "quality": ... }`. It is a separate message, so
  the reading format did not change; the watch keeps it on disk until the phone
  acknowledges it.
- When the phone is out of range, readings are **written to disk** (up to 10 000)
  and sent as soon as the link comes back, in batches of 200.
- The JSON fields are read with defaults, so adding a field is safe; removing one
  would break older versions. The protocol and the persisted state are a
  compatibility surface: additive changes only.

### Cadence

The watch **measures continuously** and **syncs rarely**. Those are two different
clocks, and the split is what buys the battery life: a burst costs a sensor, a
sync costs the radio.

| Constant | Value | Role |
|---|---|---|
| `BURST_DURATION_S` | 20 s | length of an accelerometer burst (10 Hz) |
| `TICK_S` | 30 s | cadence of the single service timer |
| `BURST_INTERVAL_S` | 300 s | gap between bursts: one reading every 5 min |
| `BURST_INTERVAL_ASLEEP_S` | 420 s | gap between bursts at night |
| `syncIntervalMin` | **120 min** | gap between two automatic syncs, changed in the watch settings (30 min, 1 h, 2 h, 3 h, 6 h) |

Between two syncs the readings pile up in the watch's on-disk queue, and the sync
pushes them **in one batch**. Nothing is lost when the phone is away: the queue
holds 10 000 readings and is flushed when the link comes back.

The phone **replays the batch at its real instants** (`SyncBatch`): the newest
reading is anchored at the arrival, and the older ones are moved back by the
spacing the watch itself measured. Applying them all at the arrival time would
collapse two hours into a few milliseconds, and the gauge would miss almost all
of it. Only *durations* come from the watch; the time base stays the phone's
clock, as the model requires.

At night the watch dozes: it samples every 7 minutes, but Doze delays its timer,
so the readings reach the phone **10 to 30 minutes apart**. The phone's engine is
built to accept that cadence, and so is the waking detector.

### Syncing on demand

An automatic sync every two hours would leave the screen showing this morning's
level. Four things override it, and none of them polls anything:

| Trigger | What happens |
|---|---|
| The phone's screen opens | if the displayed data is older than two minutes, the phone asks for a sync |
| The **Sync** button on the phone | same request, whatever the interval |
| The watch screen opens | the watch syncs as soon as the app comes up |
| The waking | the night report goes out immediately, then retries at 1, 2, 5, 10, 20 and 30 min if the link was down |

The request travels on a **second RFCOMM service, hosted by the watch**: the main
channel is opened by the watch (that is what lets it send when it wants), so a
phone-side request needs its own direction. The watch listens, the phone connects,
sends one line, reads the answer and hangs up. A listening socket wakes nothing
while it is idle, which is why it is acceptable on a device whose battery is the
constraint.

The answer carries the queue size, the interval and the watch's own battery, and
the phone shows a progress bar while it waits, then a short confirmation. Two
syncs never run at once: a request that arrives during one is coalesced, and a
batch that was already applied is recognised and ignored.

Everything is journalled: the trigger, the duration, how many readings arrived,
the watch battery, and any deferred night retry.

---

## What the watch can measure

Verified in the sources of `health-services-client` 1.1.0: Wear OS exposes
**33 measurable data types**. These are the ones used here.

| Data | Source | Rate | Use |
|---|---|---|---|
| **Movement** | Android accelerometer (standard deviation of the magnitude) | 20 s bursts every 5 min | **drives the drain** |
| **Heart rate** | Health Services `HEART_RATE_BPM` | only during a burst | raises strain, detects sleep |
| **Steps** | Health Services `STEPS` | — | **not supported** on the test watch |

### Two Wear OS 5 pitfalls

1. **Dedicated Health Services permissions.** `BODY_SENSORS` is no longer enough:
   without `android.permission.health.READ_HEART_RATE` — declared **and** granted
   at runtime — heart rate is refused with
   `Missing permissions: [android.permission.health.READ_HEART_RATE]`.
2. **`DataType.STEPS` is not measurable** on the test watch
   (`Unable to measure unsupported data type`). The app tolerates it and carries on.

### What is not accessible

- **HRV (rmssd)**: absent from the public Wear OS API. Manufacturers compute it
  in their own app and do not share it. The engine does not depend on it.
- **Sleep stages** and **skin temperature**: not exposed either. Sleep is
  therefore inferred from movement and heart rate.

---

## Watch battery usage

The first version drained the watch battery. The causes found, all fixed:

| Cause | Before | After |
|---|---|---|
| Accelerometer | ~50 Hz **continuously** | **20 s bursts every 5 min**, sensor **off** in between |
| Heart-rate sensor | could stay on after a refused burst | registered **during a burst only**, always released |
| Wake lock | 12 h `PARTIAL_WAKE_LOCK` | **none** |
| Notification | rewritten every 10 s | at most every **5 min** |
| Watch screen | refreshed every 3 s | every 30 s |
| Bluetooth retry | **unbounded `connect()`** on every send | bounded 8 s, exponential back-off to 10 min |
| Pending queue | whole file rewritten on every send | at most every 5 min |
| Radio | one send every 60 s, all day | **one batch every 2 h** (configurable), plus a manual sync when asked |
| Night data | a sleep state streamed all night | **one report at waking**, sampling slowed to 7 min while asleep |
| Double send | the timer published an empty window right after every burst | the burst's own publish counts as the last one |

The accelerometer was by far the most expensive part: moving it to bursts cuts
its consumption by more than 70×. The settings live in `CollectionService.kt`:

- `BURST_DURATION_S = 20` — length of a burst;
- `BURST_INTERVAL_S = 300` — gap between two bursts;
- `BURST_INTERVAL_ASLEEP_S = 420` — gap while the watch detects a night;
- `SEND_INTERVAL_S = 60` — gap between two sends;
- `SEND_INTERVAL_ASLEEP_S = 420` — gap while asleep.

A line of a few dozen bytes over an already-open Bluetooth socket costs far less
than a sensor: the sensor is what had to be spaced out, not the send.

The interval is expressed in the geometry of the burst as well: the activity value
is held for two thirds of the interval and then decays with a time constant equal
to the interval. Because both are ratios, lengthening the interval **stretches**
the curve instead of lowering the measured strain — the daily drain stays the same
while the watch samples less often.

**Battery saver** (watch settings) doubles the daytime interval and takes the
night one to nine minutes. That is the ceiling: the waking detector needs two
strong movements less than ten minutes apart, so a slower night cadence would
silently stop detecting the waking.

### The night the watch died

The phone's journal showed a day-long hole — the watch delivered nothing for
26 hours — and the watch was flat afterwards. The cause was the reconnection, not
the sensors: `BluetoothSocket.connect()` is blocking and has **no timeout**, and
the watch retried it on every send while the phone was unreachable. Paging the
phone for tens of seconds every few minutes empties a 295 mAh battery in a night.

`BluetoothChannel` now bounds an attempt to `CONNECT_TIMEOUT_MS = 8 s`, counts
failures, and backs off 30 s → 1 min → 2 min … up to `MAX_BACKOFF_MS = 10 min`.
Readings are never lost in the meantime: they are queued on disk and flushed in
one batch when the phone answers again.

---

## Interface

- A **drawn battery** (body, positive terminal, proportional fill) with the
  percentage **inside**, on the phone and on the watch;
- colour by level (green from 75 %, then light green, yellow, orange and red);
  **purple during sleep**;
- **system / dark / light / AMOLED theme** in Settings (AMOLED forces every
  surface to pure black);
- a **journal** screen with a plain view (one short sentence per event) and a raw
  view (technical detail), with sharing and clearing;
- a **language picker** (system, French, English);
- on the phone, the **day's curve** under the balance, and a **history** screen
  with 24 h, 7 days and 30 days, the days one by one, and export/import.

On the watch the screen is kept to what fits a round display: the gauge, one line
of state, the action, then the **watch's own battery** and the settings entry. It
scrolls vertically when the content is taller than the screen, and it stays quiet:
it redraws every 30 s.

The watch has its **settings** page: **battery saver**, the state of the link with
the phone and **Forget the phone**. Nothing else: it is meant to be read in one
glance.

### Confirmations

Actions that cannot be undone are confirmed first, with the reason spelled out:

| Action | Where |
|---|---|
| Clear the journal | phone, journal screen |
| Stop the measurement | watch, main screen |
| Forget the phone | watch, settings |
| Forget the watch | phone, settings |

### Languages

English is the default; French ships alongside it. The picker in Settings forces
a language app-wide, or follows the phone. Any other system language falls back
to English. On Android 13+ the same choice is available from the system settings
(`res/xml/locales_config.xml`); on older versions the app stores it itself.

---

## History, export and backup

The engine keeps a day in memory; the journal is a log, not a time series. The
long-term memory is therefore its own pair of files, written as the readings
arrive:

- `history.jsonl` — one point per five-minute bucket (`{"t":…,"l":…}`), kept 60
  days, then pruned and compacted;
- `nights.jsonl` — one line per night that ended (`{"t":…,"h":…,"q":…}`).

Append-only, so a crash costs at most the last point, and nothing has to rewrite
a growing file while the service is busy. A point that falls in the same bucket
overwrites the previous one, which is what a curve should show.

`GaugeHistory` (in `core`, tested without a device) does the bucketing, the
retention, the per-day aggregation and the merge used by a restore.

### The screens

- the **main screen** shows the last 24 hours in a small card; tapping it opens
  the history;
- the **history screen** offers 24 h / 7 days / 30 days, a curve, and the days
  one by one with their minimum, maximum and the night that ended each of them.

The curve is drawn in code (`TrendChartView`): a line with a light fill, a grid,
the level colours, and a **broken line wherever the data is missing for more than
45 minutes** — a gap is information, not a slope.

### Export and import

Both go through the system file picker, so the person chooses where the file
lives and no storage permission is needed. One document holds everything:

```json
{ "schema": 1, "app": "Body Battery", "appVersion": "1.0", "exportedAt": 0,
  "levels": [ { "t": 0, "l": 62.5 } ],
  "nights": [ { "t": 0, "h": 7.5, "q": 0.93 } ],
  "journal": [ { "t": 0, "p": "short sentence", "r": "technical line" } ] }
```

Import **merges**: a point already present (same five-minute bucket) is not
duplicated, an unknown section is skipped, a damaged line is ignored. Nothing is
ever deleted by an import.

### Optional Google Drive backup

Off by default, and manual: nothing is uploaded unless the person connects an
account *and* asks for a backup. The file is written to the root of their own
Drive, named `body-battery-backup.json`, exactly the document above.

| Decision | Why |
|---|---|
| Scope `drive.file` | the app only ever sees the files **it** created; it cannot read the rest of the Drive |
| OAuth 2.0 + PKCE, no Play Services | no dependency and no secret of ours; the code comes back on a **loopback** address, the only return an installed app can receive |
| Client ID from `local.properties` | it belongs to the owner's Google Cloud project, so it is never committed |
| Manual upload, explicit restore | the person keeps control; a restore merges, never replaces |

The **only** network use of the whole app is this screen. The manifest declares
`INTERNET` for it and nothing else; without a connected account the app never
opens a socket.

---

## Setting up the Google Cloud project

The backup is optional: **skip this section entirely if you just want to use the
app**. Everything else — gauge, night, history, export and import — works
without any account and without any network.

You need this only if you want the optional Drive copy, and the setup belongs to
**your** project: the client id is not a secret but it is personal, so it stays
out of the repository and is injected at build time (from `local.properties`, or
from the repository secrets in the GitHub workflow).

### 1. Create the project and the API

1. <https://console.cloud.google.com/> → project picker → **New project**
   (for example `body-battery`).
2. **APIs & Services → Library** → search **Google Drive API** → **Enable**.

### 2. Configure the consent screen

3. **APIs & Services → OAuth consent screen**.
4. User type **External**, then fill in the app name, a support e-mail and a
   developer e-mail. The logo and the links are optional for a personal app.
5. **Scopes**: add `.../auth/drive.file` (and `openid`, `email`, which the app
   also asks for so it can show which account is connected).
6. **Test users**: add your own Google account. In *Testing* mode everything
   works for the accounts on that list; publishing to *Production* would require
   Google's verification for a sensitive scope, which a personal backup does not
   need.

### 3. Create the OAuth client — type **Desktop app**

9. **APIs & Services → Credentials → Create credentials → OAuth client ID**.
10. Application type **Desktop app**. No package name, no SHA-1, no redirect URI
    to register: that is the point.
11. Create it and copy the **client ID** and the **client secret** (the console
    shows the secret once; it can be re-read from the client's page).

Why not an *Android* client? It is the obvious choice, and it does not work:
Google answers `400 invalid_request`, with the detail *"Custom URI scheme is not
enabled for your Android client"*, and it refuses the loopback address too. A
Desktop client **is** allowed to send the code back to
`http://127.0.0.1:<port>`, which is what an installed app can receive. Its
"secret" is documented by Google as non-confidential — a Desktop client is a
public client, and PKCE is what actually protects the exchange.

### 4. Give it to the build

12. In `local.properties` (gitignored, next to `sdk.dir`):

```properties
drive.clientId=1234-abcdef.apps.googleusercontent.com
drive.clientSecret=GOCSPX-...
```

13. Rebuild: `.\build.ps1`. **Without these values the screen says the backup is
    unavailable and nothing else changes.**

14. In Settings → *Backup* → *Google Drive backup*, tap **Connect my Google
    account**. The browser opens on Google's consent page (with a warning that
    the app is not verified: *Advanced → Go to ...*). Once you accept, Google
    returns the code to the app on `127.0.0.1`; the tab can be closed and the
    screen shows the connected account.

15. If the consent screen refuses the scope, add `.../auth/drive.file` to the
    **Scopes** of the consent screen (step 5) and retry.

### What the app does with it

- scope `drive.file`: it sees only the file it created;
- one file, `body-battery-backup.json`, in the root of the Drive;
- upload on demand; the previous copy is only deleted once the new one exists;
- restore merges into the phone;
- **Disconnect** forgets the tokens on the phone; the file stays in the Drive,
  and the access can be revoked at
  <https://myaccount.google.com/permissions>.

---

## Building

### Prerequisites

- **JDK 21**: AGP 9 and `jvmToolchain(21)` require it.
- **Android SDK** with platform 36 and build-tools 36 (Android Studio installs
  both). Point the build at it with `ANDROID_HOME`/`ANDROID_SDK_ROOT`, or with a
  `sdk.dir` line in a `local.properties` file (gitignored).
- **Gradle 9.1.0** on the `PATH`. The repository has no wrapper: install Gradle
  from gradle.org, or use the Gradle bundled with Android Studio.
- **adb** (Android platform-tools) to install and debug on the devices.

Versions: AGP 9.0.1, Kotlin 2.2.20 (bundled with AGP 9), `compileSdk` 36,
`targetSdk` 36, `minSdk` 30.

### Linux / macOS

```sh
export JAVA_HOME=/path/to/jdk-21
export PATH="$JAVA_HOME/bin:$PATH"
export ANDROID_HOME="$HOME/Android/Sdk"      # or write sdk.dir in local.properties

gradle :core:test :wear:assembleDebug :mobile:assembleDebug
```

### Windows

```powershell
.\build.ps1                 # tests + both APKs
.\build.ps1 -Tests          # tests only
.\build.ps1 -Install        # build, then install on the connected devices
```

`build.ps1` finds the Android Studio JDK and an installed Gradle by itself. The
same Gradle commands work directly:

```powershell
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
gradle :core:test :wear:assembleDebug :mobile:assembleDebug
```

The two APKs are written to
`mobile/build/outputs/apk/debug/mobile-debug.apk` and
`wear/build/outputs/apk/debug/wear-debug.apk`.

---

## Installing

### From a release, without building anything

Every tagged release attaches the two APKs, so using the app does **not**
require the build steps below.

1. **Phone**: download `mobile-debug.apk` and open it. Android asks to allow
   installing from that app (browser or file manager) the first time.
2. **Watch**: install `wear-debug.apk` with adb, which stays the reliable way on
   Wear OS:

```sh
adb -s <WATCH> install -r wear-debug.apk
```

3. **Open each app once**: the phone asks for notifications and Bluetooth, the
   watch for the heart-rate permissions. Collection starts by itself.
4. Within about thirty seconds the percentage appears on both screens.

Each release is signed with the build machine's debug key, which is regenerated
on every run: **uninstall the previous version before installing a newer
release**, otherwise Android refuses the update. Build with your own keystore if
you want the updates to apply in place.

The **Google Drive backup is optional**: a release built without a Google Cloud
client says "Backup unavailable" and everything else works. The section
[Setting up the Google Cloud project](#setting-up-the-google-cloud-project)
explains how to add one to your own build — it stays in your account, and each
person who uses it stores their data in their own Drive.

### Requirements

- A phone running **Android 11 (API 30) or later**.
- A **Wear OS 3 or later** watch with a heart-rate sensor.
- The watch and the phone **paired over Bluetooth** in the system settings; the
  apps only talk through that pairing and a shared RFCOMM service, so no address
  has to be configured anywhere.
- For the watch, **wireless debugging** enabled temporarily to install the APK.

### Phone

Linux / macOS:

```sh
adb devices -l
adb -s <PHONE_SERIAL> install -r mobile/build/outputs/apk/debug/mobile-debug.apk
```

Windows (PowerShell):

```powershell
adb devices -l
adb -s <PHONE_SERIAL> install -r mobile\build\outputs\apk\debug\mobile-debug.apk
```

### Watch, over wireless debugging

1. On the watch, open **Settings → System → Developer options → Wireless
   debugging** and enable it.
2. Tap **Pair device with pairing code** and keep the IP address, the pairing
   port and the six-digit code it shows.
3. Pair and connect from the computer (the pairing port and the debugging port
   are different):

```sh
adb pair <WATCH_IP>:<PAIR_PORT>        # type the six-digit code when asked
adb connect <WATCH_IP>:<DEBUG_PORT>    # the port shown on the Wireless debugging screen
adb devices -l
```

4. Install the watch APK and grant the runtime permissions it needs:

```sh
adb -s <WATCH_IP>:<DEBUG_PORT> install -r wear/build/outputs/apk/debug/wear-debug.apk
for p in android.permission.BODY_SENSORS \
         android.permission.health.READ_HEART_RATE \
         android.permission.POST_NOTIFICATIONS \
         android.permission.BLUETOOTH_CONNECT \
         android.permission.BLUETOOTH_SCAN; do
  adb -s <WATCH_IP>:<DEBUG_PORT> shell pm grant com.bodybattery.wear "$p"
done
```

Windows (PowerShell):

```powershell
adb pair <WATCH_IP>:<PAIR_PORT>
adb connect <WATCH_IP>:<DEBUG_PORT>
adb -s <WATCH_IP>:<DEBUG_PORT> install -r wear\build\outputs\apk\debug\wear-debug.apk
$permissions = @(
    "android.permission.BODY_SENSORS",
    "android.permission.health.READ_HEART_RATE",
    "android.permission.POST_NOTIFICATIONS",
    "android.permission.BLUETOOTH_CONNECT",
    "android.permission.BLUETOOTH_SCAN"
)
foreach ($permission in $permissions) {
    adb -s <WATCH_IP>:<DEBUG_PORT> shell pm grant com.bodybattery.wear $permission
}
```

The wireless-debugging port changes every time it is re-enabled: reconnect with
the new port. Turn wireless debugging off once the installation is done, and do
not use it on a shared or public network. Never run `adb tcpip`.

`build.ps1 -Install` installs both APKs and grants the watch's Health Services
permissions once both devices appear in `adb devices`; the app asks for the
remaining runtime permissions when it first opens.

`install -r` keeps the app data only if the APK is signed with the same key as the
installed one. A debug build made on another machine has a different key: back up
the journal and the state first, uninstall, install, then restore.

### Using it


1. **Phone**: open *Body Battery*, accept notifications.
2. **Watch**: open *Body Battery*, accept the permissions. Collection starts by
   itself; the button stops it or restarts it.
3. Within about 30 s the percentage appears on both sides.

The services do not start by themselves after an installation: open each app
once.

### First connection and changing devices

Each side pins the first device that answers it: the phone remembers the watch
after its first valid reading, and the watch remembers the phone after its first
valid state reply. From then on each side only talks to that device, so another
paired accessory cannot send readings.

To move to another watch or phone, clear the pairing on the side that keeps the
old address: **Forget the watch** in the phone settings and **Forget the phone**
on the watch screen. The next valid exchange pins the new device.

`diagnostic.ps1` (PowerShell) and `diagnostic.sh` (Git Bash) show device state
and the useful logs.

---

## Tuning the gauge

Every constant lives in `core/src/main/kotlin/com/bodybattery/core/Settings.kt`:

| Parameter | Effect |
|---|---|
| `drainPerHour` | drain rate on an ordinary day (calibrated from real days: 1.2 point/h at the reference strain, about four points an hour of ordinary waking life) |
| `sleepCharge` | recharge rate during sleep |
| `referenceActivity` | acceleration standard deviation that counts as "strain 100" (1.5 ≈ walking) |
| `minSleepQuality`, `minNightCeiling` | lower bounds of sleep quality |
| `stillActivityThreshold`, `wakeActivityThreshold` | what counts as calm and as a clear movement |
| `sleepHeartRateMargin`, `wakeHeartRateSustainMin` | relative heart-rate limit and sustained rise |
| `minSleepDurationMin`, `offWristGraceReadings` | sleep detection |
| `maxIntegrationGapMin` | longest time one reading can account for |

The **heart** parameters are not all in that list: max and resting heart rate come
from the profile (`Preferences.settings()`), so from Settings if the person
enters them, otherwise from auto-calibration.

After a change, `.\build.ps1 -Tests` replays the 86 behaviour tests: the gauge
rises at night, falls during the day, does not saturate, does not drift, tells a
good night from a bad one, copes with sparse readings, and works with no
calibration at all.

---

## Privacy and security

- **Everything stays on the two devices by default.** The only link is the
  Bluetooth socket between the watch and the phone. There is no account, no
  analytics and no tracking.
- **The one exception is the Google Drive backup**, which is optional, off by
  default and manual: it requires connecting an account and tapping *Back up
  now*. The manifest declares `INTERNET` for that screen only; without a
  connected account the app never opens a socket. The scope is `drive.file`, so
  the app can only see the file it created.
- The app stores its state, its preferences, its history and a journal in the
  app's private storage. Anything that leaves the phone does so through a
  gesture: the manual export (a file you choose), the share button of the
  journal, or the backup above.
- The phone listens with the secure RFCOMM variant, between two paired devices.
- No secret is needed to build or run the project. The OAuth client ID lives in
  `local.properties`; API keys, keystores and personal files are listed in
  `.gitignore` and must never be committed. The tokens stay in the app's private
  storage and never appear in a log.

---

## Known limitations

- **The phone only refreshes at the sync interval** (two hours by default) unless
  something asks for more: opening the screen, the Sync button, opening the watch
  app. That is the trade the battery win is made of — the watch keeps measuring
  at full resolution, but the level shown between two syncs is the last known one.
- **The curve keeps 60 days**, in five-minute buckets. Older points are pruned
  when the app starts; the file is compacted at the same time.
- **The Drive backup is manual**: no scheduled upload. It is a deliberate
  choice — a background upload would be another thing running at night.
- **No HRV, no sleep stages, no skin temperature** on Wear OS: that data is
  proprietary and absent from the public API. Recharge is a single rate,
  modulated by an early-night curve and by the estimated quality, which in
  practice follows the duration of the night.
- **The watch dozes at night**: readings arrive 10 to 30 minutes apart, because
  Doze delays the service timer. The 30-minute cap on one integration step is a
  compromise: it covers that cadence while bounding the damage (about 6 points at
  worst) if the phone is killed for hours.
- **Watch on its charger**: still, and with no heart rate. A night needs a recent,
  real heart-rate sample, and twenty minutes off the wrist close it, so a watch on
  a table does not report a night. A watch that is worn and perfectly still
  remains indistinguishable from light sleep.
- **The night arrives at waking**: during the night the phone only drains the
  gauge; the reported night is applied once, when the watch detects the waking.
  This is deliberate: it is what keeps the night's duration real instead of
  fragmenting it, and it is also what costs the least radio time.
- **The gauge starts at 65 %** on first install, then converges over one night.
  State is persisted afterwards.
- **The rate constants** (`drainPerHour`, `sleepCharge`, `referenceActivity`) are
  calibrated against one person. They are the three levers to adjust if the gauge
  drains too fast or too slowly. The heart parameters are either learned or
  entered in Settings — nothing is hard-coded.
- **A day costs about what a night restores.** `drainPerHour` was halved after
  the first days of real data: at 2.4 the gauge fell by eight points an hour on
  an ordinary waking day (an acceleration standard deviation around 1 m/s2, which
  is light activity with walks) and went from 72 % in the morning to 0 % in the
  early afternoon, while a 7.6 h night only restores about 72 points. At 1.2 the
  same day costs about 68 points over seventeen waking hours, so an ordinary day
  ends around 30 % and only a heavy one approaches zero. `sleepCharge` went from
  0.145 to 0.165 points a minute for the other half of the balance: a night has to
  give the day back **with a margin**, otherwise a gauge that had emptied stayed
  empty for days (a 7.6 h night now restores about 80 points). The reachable
  level is still capped by the night quality, so a short night still ends clearly
  lower. Three tests lock this down: an ordinary day must not empty the gauge,
  twelve hours of real effort must cost clearly more, and a short night must stay
  below a long one.
- **The journal belongs to one installation**: it is lost if the app is
  uninstalled without a backup.

---

## License

MIT — see [LICENSE](LICENSE). The icons are vector paths written for this project.
