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
│   └── Protocol.kt              JSON serialisation, paths, DNS-SD service type
├── mobile/      phone app
│   ├── ui/BatteryView.kt        hand-drawn battery
│   ├── ui/SettingsActivity.kt   profile, language, theme
│   ├── Preferences.kt           preference storage
│   ├── NsdAdvertiser.kt         DNS-SD advertisement of the server
│   ├── MeasurementServer.kt     local HTTP server
│   ├── BatteryService.kt        background service: receive, poll, address
│   ├── SharedState.kt           shared state, persisted to disk
│   └── MainActivity.kt
└── wear/        watch app
    ├── Sensors.kt               Health Services + accelerometer bursts
    ├── PhoneDiscovery.kt        DNS-SD lookup of the phone
    ├── CollectionService.kt     aggregation, send over HTTP or Data Layer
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

**This is the delicate part of the project.**

The normal path between Wear OS and a phone is the *Data Layer* (Play Services).
On the device pair this was developed against, it **does not deliver**: the Play
Services logs say so explicitly

```
W/WearableService: Failed to deliver message to AppKey[...];
   Event[onMessageReceived, action=/bodybattery/..., source=c7a5774a]
```

while telemetry shows the data does leave over Bluetooth (`DataItem SET`
increments). The delivery layer towards the apps is what fails, and no
application code can fix that.

The watch therefore tries **two channels in order**:

```
1. HTTP on the local network
   watch ──POST /reading──> phone server :8080
         <──200 + JSON state──
2. Data Layer (Bluetooth) as a fallback, if no POST succeeds
```

**No address is configured anywhere.** The watch finds the phone by itself
through a DNS-SD advertisement: the phone publishes a `_bodybattery._tcp` service
(`NsdAdvertiser`), the watch looks it up and resolves it (`PhoneDiscovery`). This
works on any network, and survives an address change or a network change.

- The phone opens a small HTTP server (`MeasurementServer`), advertises the
  service, and displays its address on screen for diagnostics.
- The watch resolves the service and posts each reading. **The HTTP response
  carries the gauge state**, which is what replaces a return message.
- The phone re-reads the Data Layer **every 10 s**, which makes the Bluetooth
  fallback genuinely usable.
- Off Wi-Fi (5G, travelling), the watch switches to the Data Layer: readings
  stay queued and go out over HTTP again once the network is back.
- If the Data Layer does not deliver either, readings stay queued on the watch —
  nothing is lost.

The server only accepts `POST /reading` and `GET /state`, and returns nothing but
the gauge state. It can therefore be tested from a computer on the same network:

```bash
curl http://<PHONE_IP>:8080/state
# {"v":1,"level":66.06,"percentage":66,"strain":4.27,"phase":"ASLEEP",...}
```

If port 8080 is taken by another application, the server tries the next nine
ports instead of failing, and advertises the one it actually got.

---


### Bluetooth socket, independent of Play Services

Because the Data Layer does not deliver on every device pair, the two apps also
talk over a plain Bluetooth RFCOMM socket. The watch and phone are paired at the
system level, so this works even when the phone is on mobile data and the watch
is not on Wi-Fi — the case the local HTTP server cannot serve.

- the phone listens on a fixed service UUID (Protocol.BLUETOOTH_UUID);
- the watch opens the socket, writes one JSON reading per line, and gets the
  gauge state back on the same connection;
- the socket is kept open between sends: Bluetooth is already up for the Wear
  connection, so a line costs almost nothing, while reconnecting each time would
  page the phone.

Channel order on the watch: local HTTP first (cheapest when both are on the same
network), then this socket, then the Data Layer as a last resort.

## What the watch can measure

Verified in the sources of `health-services-client` 1.1.0: Wear OS exposes
**33 measurable data types**. These are the ones used here.

| Data | Source | Rate | Use |
|---|---|---|---|
| **Movement** | Android accelerometer (standard deviation of the magnitude) | 30 s bursts every 3 min | **drives the drain** |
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

The first version drained the watch battery. Four causes, all fixed:

| Cause | Before | After |
|---|---|---|
| Accelerometer | ~50 Hz **continuously** | **30 s bursts every 3 min**, sensor **off** in between |
| Wake lock | 12 h `PARTIAL_WAKE_LOCK` | **none** |
| Notification | rewritten every 10 s | once per send |
| Watch screen | refreshed every 3 s | every 30 s |

The accelerometer was by far the most expensive part: moving it to bursts cuts
its consumption by more than 70×. The settings live in `CollectionService.kt`:

- `BURST_DURATION_S = 30` — length of a burst;
- `BURST_INTERVAL_S = 180` — gap between two bursts;
- `SEND_INTERVAL_S = 30` — gap between two sends.

A POST of a few dozen bytes costs far less than a sensor: the sensor is what had
to be spaced out, not the send. To cut consumption further, raise
`BURST_INTERVAL_S` to 900.

---

## Interface

- A **drawn battery** (body, positive terminal, proportional fill) with the
  percentage **inside**, on the phone and on the watch;
- colour by level; **purple during sleep**;
- **dark / light / automatic theme** in Settings;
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
- **Watch on its charger**: still, and with no heart rate, so it looks like
  sleep. The gauge rises while the watch charges.
- **The gauge starts at 65 %** on first install, then converges over one night.
  State is persisted afterwards.
- **A gap longer than 5 minutes** (watch taken off) only counts as 2 minutes: the
  gauge does not drain while the watch sits on a table.
- **The rate constants** (`drainPerHour`, `sleepCharge`, `referenceActivity`) are
  calibrated against one person. They are the three levers to adjust if the gauge
  drains too fast or too slowly. The heart parameters are either learned or
  entered in Settings — nothing is hard-coded.

---

## License

MIT — see [LICENSE](LICENSE). The icons are vector paths written for this project.