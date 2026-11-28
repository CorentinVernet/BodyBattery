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
| Battery, state, sleep quality, today's balance, settings | Battery, state, start/stop |

---

## Contents

- [Architecture](#architecture)
- [The model](#the-model)
- [Watch ↔ phone communication](#watch--phone-communication)
- [What the watch can measure](#what-the-watch-can-measure)
- [Watch battery usage](#watch-battery-usage)
- [Interface](#interface)
- [Building](#building)
- [Installing](#installing)
- [Tuning the gauge](#tuning-the-gauge)
- [Known limitations](#known-limitations)

---

## Architecture

```
app/
├── core/        algorithm + protocol — pure Kotlin, no Android, unit-tested
│   ├── Settings.kt              every tunable constant of the model
│   ├── BodyBatteryEngine.kt     charge/drain integration, sleep quality
│   ├── Reading.kt               the packet exchanged + the exposed state
│   └── Protocol.kt              JSON serialisation + the Bluetooth service UUID
├── mobile/      phone app
│   ├── ui/BatteryView.kt        hand-drawn battery
│   ├── ui/SettingsActivity.kt   profile, language, theme
│   ├── Preferences.kt           preference storage
│   ├── BluetoothBridge.kt       RFCOMM server for the watch
│   ├── BatteryService.kt        foreground service, watchdog, notification
│   ├── KeepAliveReceiver.kt     restarts the service if the system kills it
│   ├── SharedState.kt           shared state, persisted to disk
│   └── MainActivity.kt
└── wear/        watch app
    ├── Sensors.kt               Health Services + accelerometer bursts
    ├── BluetoothChannel.kt      RFCOMM client towards the phone
    ├── CollectionService.kt     sampling, on-disk queue, sending
    ├── WearBatteryView.kt       battery for a round screen
    └── WatchActivity.kt
```

The `:core` module has no Android dependency: it is tested on its own with
`gradle :core:test`. That makes the model changeable without a device.

---

## The model

For every reading (one per minute), the engine computes two flows and integrates:

```
strain   = max( movement , heart ) × HRV_modulation    (0-100)
drain    = drainPerHour × strain / referenceStrain
recharge = asleep ? sleepCharge × quality × circadian_curve
                  : passive_late_evening_rest
level   += (recharge − drain) × duration
```

**Movement strain is a standard deviation of acceleration**, never a mean: a
still watch reads about 9.8 m/s² (gravity) and would saturate strain
permanently. Walking is around 1.5 m/s².

### How sleep is detected

Wear OS exposes neither sleep stages nor skin temperature, so sleep is inferred
from movement and heart rate:

- **calm is accumulated**, not required without interruption. A real sleeper
  turns over every twenty minutes; a strict "no movement for 30 min" timer was
  reset by every turn-over, so the night was reported as barely an hour. Calm
  minutes now add up, and an isolated movement neither adds nor resets them;
- the waking heart-rate limit is **relative to the learned resting rate**
  (`sleepHeartRateMargin` above it). A sleeping adult's heart rate is 55-70 bpm,
  so the old absolute 62 bpm threshold treated a normal night as "activity":
  the night never opened, or one sample woke it;
- a waking needs a **clear** signal: a strong movement (walking), three moving
  readings in a row, or a heart rate that stays elevated for three minutes. One
  turn-over or one noisy optical sample no longer ends the night;
- one off-wrist reading no longer closes the night either: the availability flag
  flaps while the optical sensor acquires its signal. Three in a row do.

`SleepDetectionTest` replays the real night recorded in the phone's journal, so
these rules are checked against what actually happened.

### No calibration is needed

The app works from the first launch, without anyone knowing their own numbers:

| Quantity | Without configuration | If the person enters it |
|---|---|---|
| Max heart rate | estimated with `220 − age` | used as given |
| Resting heart rate | **learned** from the readings (lowest value seen: fast fall, near-zero rise) | pinned value |

Age itself has a neutral default. `AutoCalibrationTest` locks this property down:
the default settings contain **no** personal value, resting heart rate is
learned, an outlying reading (sensor dropping out) is ignored, and the gauge
stays usable both at rest and during effort with no calibration at all.

### Waking level reflects sleep quality

This is a requirement of the model, covered by `SleepQualityTest`:

| Night | Level on waking (starting from 30 %) |
|---|---|
| 9 h, good recovery | ~97 % |
| 8 h | ~89 % |
| 7 h | ~80 % |
| 6 h | ~72 % |
| 5 h | ~64 % |
| 4 h | ~56 % |
| 3 h | ~48 % |

Quality combines **duration 55 %**, **HRV 30 %**, **skin temperature 15 %**. It
acts in two ways:

- on the **rate** of recharge;
- on the **ceiling** reachable during the night (`quality × 100`, bounded by
  `minNightCeiling`).

Without that ceiling, a long enough night always saturated at 100 and the gauge
stopped telling a good night from a bad one. That was the flaw of the first
version.

### Sleep detection

Three conditions at once, held over time:

1. standard deviation of acceleration **< 0.12 m/s²** (an awake seated person
   sits at 0.1-0.4, so stays above the threshold);
2. heart rate **< 62 bpm**;
3. for at least **30 minutes** in a row.

Waking is triggered by a clear movement or a rise in heart rate.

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
the phone on mobile data, and without Play Services.

```
watch ──reading (JSON, one line)──> phone : RFCOMM socket
      <──gauge state (JSON, one line)──
```

- `BluetoothBridge` (phone) listens once, for the lifetime of the service, on a
  fixed service UUID. It must not be closed between sessions: closing it made the
  watch's next connection fail with *"socket might closed or timeout"*, which is
  what silently broke a whole night.
- `BluetoothChannel` (watch) keeps the socket open between sends. Bluetooth is
  already up for the Wear connection, so a line costs almost nothing; only the
  read needs a watchdog, since a Bluetooth socket has no `SO_TIMEOUT`. A failed
  or silent link is retried with an exponential back-off (30 s to 10 min) and a
  bounded 8 s `connect()`: paging a phone that is out of range all night is what
  emptied a charged watch in one night.
- Every reading is acknowledged with the current state, so the watch displays the
  same gauge as the phone.
- When the phone is out of range, readings are **written to disk** (up to 10 000)
  and sent as soon as the link comes back, in batches of 200.

---


## What the watch can measure

Verified in the sources of `health-services-client` 1.1.0: Wear OS exposes
**33 measurable data types**. These are the ones used here.

| Data | Source | Rate | Use |
|---|---|---|---|
| **Movement** | Android accelerometer (standard deviation of the magnitude) | 20 s bursts every 3 min | **drives the drain** |
| **Heart rate** | Health Services `HEART_RATE_BPM` | ~1 s | raises strain |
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
  in their own app and do not share it. The engine does not depend on it — it
  uses a slow reference of the variability that is available.
- **Sleep stages**: proprietary as well. Sleep is therefore inferred from
  movement and heart rate.

---

## Watch battery usage

The first version drained the watch battery. The causes found, all fixed:

| Cause | Before | After |
|---|---|---|
| Accelerometer | ~50 Hz **continuously** | **20 s bursts every 3 min**, sensor **off** in between |
| Wake lock | 12 h `PARTIAL_WAKE_LOCK` | **none** |
| Notification | rewritten every 10 s | at most every **5 min** |
| Watch screen | refreshed every 3 s | every 30 s |
| Bluetooth retry | **unbounded `connect()`** on every send | bounded 8 s, exponential back-off to 10 min |
| Pending queue | whole file rewritten on every send | at most every 5 min |

The accelerometer was by far the most expensive part: moving it to bursts cuts
its consumption by more than 70×. The settings live in `CollectionService.kt`:

- `BURST_DURATION_S = 20` — length of a burst;
- `BURST_INTERVAL_S = 180` — gap between two bursts;
- `SEND_INTERVAL_S = 30` — gap between two sends.

A POST of a few dozen bytes costs far less than a sensor: the sensor is what had
to be spaced out, not the send. To cut consumption further, raise
`BURST_INTERVAL_S` to 900.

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
- colour by level; **purple during sleep**;
- **dark / light / AMOLED / automatic theme** in Settings; AMOLED paints every
  surface pure black, so an OLED panel switches those pixels off;
- a **language picker** (system, French, English);
- the watch stays deliberately minimal: battery, state, one button.

### Languages

English is the default; French ships alongside it. The picker in Settings forces
a language app-wide, or follows the phone. Any other system language falls back
to English. On Android 13+ the same choice is available from the system settings
(`res/xml/locales_config.xml`); on older versions the app stores it itself.

---

## Building

```powershell
cd app
.\build.ps1                 # tests + both APKs
.\build.ps1 -Tests          # tests only
.\build.ps1 -Install        # build, install and grant permissions
```

The script finds the Android Studio JDK and the machine's Gradle by itself. There
is no Gradle wrapper in this repository: opening the project in Android Studio
generates one if you prefer that route.

Versions: AGP 9.0.1, Kotlin 2.2.20 (bundled with AGP 9), JDK 21, `compileSdk` 36,
`minSdk` 30.

---

## Installing

```powershell
# Phone
adb install -r app\mobile\build\outputs\apk\debug\mobile-debug.apk

# Watch (wireless debugging: Settings > Developer options > Wireless debugging)
adb connect <WATCH_IP>:5555
adb -s <WATCH_IP>:5555 install -r app\wear\build\outputs\apk\debug\wear-debug.apk

# Required: Health Services permissions
adb -s <WATCH_IP>:5555 shell pm grant com.bodybattery.wear android.permission.health.READ_HEART_RATE
adb -s <WATCH_IP>:5555 shell pm grant com.bodybattery.wear android.permission.BODY_SENSORS
adb -s <WATCH_IP>:5555 shell pm grant com.bodybattery.wear android.permission.ACTIVITY_RECOGNITION
```

`build.ps1 -Install` does all of that.

### Using it

1. **Phone**: open *Body Battery*, accept notifications.
2. **Watch**: open *Body Battery*, accept the permissions. Collection starts by
   itself; the button stops it or restarts it.
3. Within about 30 s the percentage appears on both sides.

`diagnostic.ps1` (PowerShell) and `diagnostic.sh` (Git Bash) show device state
and the useful logs.

---

## Tuning the gauge

Every constant lives in `core/src/main/kotlin/com/bodybattery/core/Settings.kt`:

| Parameter | Effect |
|---|---|
| `drainPerHour` | drain rate on an ordinary day |
| `sleepCharge` | recharge rate during sleep |
| `referenceActivity` | acceleration standard deviation that counts as “strain 100” (1.5 ≈ walking) |
| `minSleepQuality`, `minNightCeiling` | lower bounds of sleep quality |
| `sleepActivityThreshold`, `sleepHeartRateThreshold`, `minSleepDurationMin` | sleep detection |

The **heart** parameters are not in that list: they come from the profile
(`Preferences.settings()`), so from Settings if the person enters them, otherwise
from auto-calibration.

After a change, `.\build.ps1 -Tests` replays the 23 behaviour tests: the gauge
rises at night, falls during the day, does not saturate, does not drift, tells a
good night from a bad one, and works with no calibration at all.

---

## Known limitations

- **The Data Layer does not deliver** on the device pair this was developed
  against. Everything therefore goes over the local network, **with a Bluetooth
  fallback** — but freshness off Wi-Fi depends on a layer that has shown
  weaknesses. That is the point to watch while travelling. On other devices the
  Data Layer may well work and make the fallback transparent.
- **No HRV or sleep stages**: that data is proprietary and absent from the
  public Wear OS API. Recharge is a single rate, modulated by a circadian curve
  and by the estimated quality.
- **Watch on its charger**: still, and with no heart rate. A night now needs a
  recent, real heart-rate sample, and three consecutive off-wrist readings close
  it, so a watch on a table no longer recharges the gauge.
- **The gauge starts at 65 %** on first install, then converges over one night.
  State is persisted afterwards.
- **A gap longer than 30 minutes** (phone killed for hours) counts as 30 minutes:
  the watch dozes at night and its readings can be half an hour apart, so the cap
  has to sit above that cadence — otherwise the night recharges almost nothing.
- **The rate constants** (`drainPerHour`, `sleepCharge`, `referenceActivity`) are
  calibrated against one person. They are the three levers to adjust if the gauge
  drains too fast or too slowly. The heart parameters are either learned or
  entered in Settings — nothing is hard-coded.

---

## License

MIT — see [LICENSE](LICENSE). The icons are vector paths written for this project.