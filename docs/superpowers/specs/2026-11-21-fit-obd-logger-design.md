# Fit OBD Logger — Design

Date: 2026-11-21
Status: Draft, awaiting owner approval

## Intent

The owner drives a 2019 Honda Fit and owns an OBDLink MX+ Bluetooth OBD-II
adapter and a Motorola Edge 70 Android phone (a travel phone with no cellular
service; Wi-Fi only). They want the phone to log as much engine data as the
car will give, on every drive, without them having to do anything. Over
months, that history gets exported and handed to an AI model (ChatGPT, Claude)
that looks for long-term trends and gives them analysis of the car's health.

The value is in a **long, unbroken, trustworthy history**. A missed trip, a
silent gap, or a made-up number is worse than a missing sensor.

A previous attempt (a single-file web page written with another AI tool) failed:
Chrome on Android cannot reliably open the MX+'s Bluetooth Classic serial link,
the page could not log in the background, and most of its "102 channels" were
hard-coded demo values or invented Honda codes. Nothing from it is reused
except as a reference for standard Mode 01 decoding.

## Long-term direction

The owner's end goal is to **collect as much data as possible** from the car
and phone. The phases below are an order of work, not a ceiling: each phase
should widen coverage, and nothing in v1 should make wider coverage harder.
Over time that means every standard OBD-II reading the car supports, every
module in the car that will answer (engine, transmission, ABS, and others),
verified Honda-specific readings, and useful phone sensors (GPS now;
accelerometer later). Data is only added if it is real and verifiable.

## Goals

1. **Reliable connection** to the OBDLink MX+ over Bluetooth Classic (SPP/RFCOMM).
2. **Hands-free logging.** Once set up, every drive is recorded with no taps:
   the app connects when the car is running and closes the trip when it stops.
3. **Log everything the car supports**, discovered from the car itself at each
   connection (not a hard-coded list), polled in priority tiers.
4. **Never lose data.** Samples are written to on-phone storage as they arrive;
   an app crash, phone restart, or killed process loses at most a few seconds.
5. **Honest data.** Every stored value came from the car or the phone's sensors.
   No demo, simulated, or estimated values in the database or exports. Gaps are
   recorded as gaps.
6. **Live view** while driving: a simple screen showing the current readings and
   the logger's health.
7. **Per-trip summary** computed automatically at the end of each trip.
8. **AI-ready export**: one action produces files an AI model can read and
   understand on its own (see Export).

## Non-goals (v1)

- iPhone support. (The MX+ uses Apple's accessory program on iOS; not pursued.)
- Calling an AI service from inside the app. Not wanted (confirmed 2026-11-21): the analysis
  happens outside the app, on one combined dataset built from these exports and the owner's
  ChatGPT master spreadsheet.
- Cloud sync or accounts. Everything stays on the phone until exported.
- Honda-specific ("enhanced", Mode 22) readings such as CVT fluid temperature.
  These are a planned **phase 2**, only after the standard logger is solid and
  only with codes verified from a real source and tested on this car. v1 should
  be structured so they can be added as data, not a rewrite (see PID catalog).
- Play Store publishing. The app is installed directly from an APK file.
- Fancy charts and in-app trend analysis. The AI does the analysis.
- Integrating the owner's existing ChatGPT-made master spreadsheet for the car.
  Planned as a **later project**, once v1 works. The end goal is **one big dataset** (spreadsheet or
  database) combining the app's data with that log (maintenance, fuel-ups, odometer), which is
  what gets analyzed. v1 should not block it: keep
  the trip summary columns clearly named and documented so they can be mapped
  onto that spreadsheet later.
- The old app's extras (checkup wizard, idle relearn timer, parts/torque table,
  mechanic proof sheet, microphone "rattle" detection).

## Anti-goals (failure even if it technically works)

- Any fake, demo, placeholder, or default value ending up in logged data.
- Gaps that look like real data (e.g. a stale value repeated for minutes with
  no indication).
- **Sending anything to the car that changes its state.** The app is read-only:
  no clearing trouble codes, no actuator tests, no writes. (Clearing codes also
  resets readiness monitors and Mode 06 history, destroying exactly the data
  we want.)
- Keeping the MX+ or car electronics awake after the car is off and draining
  the 12 V battery.
- A screen that demands attention while driving.
- Needing the owner to open the app or press anything for a normal drive.

## Constraints and facts

- **Car:** 2019 Honda Fit, 1.5 L direct-injection engine, CVT. OBD-II over
  ISO 15765-4 CAN, 11-bit, 500 kbps (ELM `ATSP6`). Engine ECU answers at `7E8`
  (requests to `7E0` or functional `7DF`); transmission ECU, if it answers
  standard requests, at `7E9`.
- **Adapter:** OBDLink MX+ (STN-family chip, ELM327-compatible command set plus
  ST extensions). Bluetooth Classic, SPP UUID
  `00001101-0000-1000-8000-00805F9B34FB`. Has its own auto-sleep when the car
  is off; it must be allowed to sleep. Its physical button is only for pairing.
- **Phone:** Motorola Edge 70, recent Android (assume Android 15–16; target the
  current SDK). No SIM/cellular. GPS works without cellular, with a slower first
  fix. Motorola's battery optimization is aggressive; the app must use a proper
  foreground service and walk the owner through exempting it from battery
  optimization once.
- **Throughput:** the car answers one request at a time. Expect roughly
  20–50 PID values per second total with multi-PID requests (up to 6 PIDs per
  Mode 01 request on CAN). Tiering spends this budget.
- **Build environment:** built in a cloud session. The Android SDK download host
  (`dl.google.com`) is currently blocked by this session's network policy;
  `maven.google.com` is reachable. Building the APK here needs that host
  allowed (one environment change), or the owner builds locally.

## Approaches considered

| | Approach | Trade-off |
|---|---|---|
| **A (chosen)** | Native Android app in Kotlin; Bluetooth Classic via Android APIs; foreground service for background logging; on-phone database. | Most up-front work; each change is a new APK install. Only option that reliably solves both the Bluetooth link and background logging. |
| B | Keep a web UI, wrap it in an Android shell (e.g. Capacitor) with a native Bluetooth/background plugin. | Easier UI changes, but the hard parts are still native code, and there are now two layers to maintain. |
| C | Record with an existing app (OBDLink app, Car Scanner) and build only an export/analysis tool on their CSVs. | Fastest, and OBDLink sells a verified Honda enhanced-data add-on. But exports are manual per drive and logging rates/coverage are out of our control. |

The owner chose **A**, because hands-free logging and "log as much as possible"
are exactly what B and C do worst.

## What the owner decided

- Native Android app (approach A).
- Log as much as the car supports. More important readings refresh faster,
  less important ones slower.
- Automatic start/stop of logging; no taps for a normal drive.
- Analysis happens outside the app: export, then give the files to an AI.
- Starting from scratch is fine; the old app is not a base.
- Code lives in a **private GitHub repository** on the owner's account.
- The owner **will test early builds in the car** and send back logs.
- The phone **comes and goes with the owner, on battery** (not mounted or
  charging in the car).

## Design

### Components

1. **Connection manager** — owns the Bluetooth RFCOMM socket to the paired MX+
   (selected once in settings by name/address). Handles connect, read/write,
   timeouts, and reconnect with backoff.
2. **Adapter protocol layer** — sends ELM/STN commands and reads until the `>`
   prompt. Initializes the adapter (reset, echo off, linefeeds off, spaces off,
   headers on, protocol CAN 11/500), and parses responses robustly, including
   multi-frame (ISO-TP) responses, `NO DATA`, `STOPPED`, `CAN ERROR`,
   `BUS INIT` etc. Parses by ECU header and frame structure, never by searching
   the response text for a substring.
3. **PID discovery** — on each connection, query the supported-PID bitmaps
   (Mode 01 PIDs `00`, `20`, `40`, … until unsupported) per responding ECU, and
   read VIN (Mode 09 PID 02). The set of polled PIDs is whatever the car says it
   supports, intersected with what the catalog knows how to decode. Unknown but
   supported PIDs are still logged as raw hex so nothing is thrown away.
4. **PID catalog** — a data table (not code branches) of known PIDs: mode, PID,
   target ECU/header, name, unit, decoder formula, tier. All SAE J1979 Mode 01
   PIDs a 2019 car may support should be present. Phase-2 Honda Mode 22 entries
   are added to this same table later.
5. **Poll scheduler** — round-robin across tiers so faster tiers get more of the
   budget. Starting tiers (builder may tune from measured rates):
   - *Fast* (target ≥ 5 Hz): RPM, vehicle speed, throttle, relative throttle,
     accelerator pedal, engine load, MAF, MAP, O2/lambda sensors, timing advance.
   - *Medium* (~1 Hz): short/long fuel trims, commanded lambda, intake air temp,
     fuel rail pressure, EVAP purge, catalyst temps.
   - *Slow* (every 10–30 s): coolant temp, control module voltage, ambient temp,
     barometric pressure, fuel level, distance/time counters, run time.
   - *Once per trip* (at start, and again before close if the car is still
     answering): VIN, stored/pending/permanent trouble codes (Modes 03/07/0A),
     readiness monitors (Mode 01 PID 01, PID 41), Mode 06 test results, and
     Mode 09 in-use performance counters if supported.
   - Adapter battery voltage (`ATRV`) in the slow tier.
   Uses multi-PID requests where the ECU allows.
6. **Phone sensors** — GPS (lat, lon, altitude, GPS speed, heading, accuracy)
   at ~1 Hz while a trip is active. Accelerometer is out of scope for v1.
7. **Trip detector** — see Trip lifecycle.
8. **Recorder** — writes every sample to the database as it arrives (batched,
   with at most a few seconds buffered), plus event rows.
9. **Summarizer** — at trip close, computes the trip summary row.
10. **Exporter** — produces the export bundle.
11. **UI** — three screens: Live, Trips, Settings/Setup.

### Delivery and updates

- Code in the owner's private GitHub repository. GitHub Actions builds a
  **signed release APK** on each tagged version and attaches it to a GitHub
  Release; the owner downloads it on the phone (over Wi-Fi) and installs it.
- One release signing key, generated once, stored as a GitHub Actions secret,
  with a backup copy given to the owner to keep offline. Every version must be
  signed with this key so updates install over the old version **without an
  uninstall** (an uninstall deletes the database). Losing the key means the
  next install wipes history, so the backup matters.
- Database schema changes ship with migrations; no destructive migrations,
  ever. Export-before-update is recommended in release notes as a safety net.
- Builds can also be produced in the cloud session if `dl.google.com` is
  allowed, but GitHub Actions is the normal path.

### Phased delivery

- **Phase 0, capture build:** pairs with the MX+, connects, initializes, runs
  discovery (supported PIDs per ECU, VIN, whether multi-PID requests work, how
  fast the car answers), polls every supported Mode 01 PID round-robin, reads
  codes/readiness/Mode 06 once, and saves a full raw adapter transcript plus
  timing. One "Share log" button. Started manually; no auto-start yet. The
  owner drives with it once or twice and sends the logs back.
- **Phase 1, v1:** everything in this document, tuned from the Phase 0 logs
  (tiers, rates, which PIDs to batch, timeouts). Phase 0 transcripts become the
  test fixtures for the parser and decoders.
- **Phase 1 follow-ons (agreed 2026-11-21):**
  - **Automatic backups with restore** (part of v1): when on Wi-Fi, copy a backup of the database to
    Google Drive or Download; a tested restore lets a new phone continue the full history.
  - **In-app warnings** (after 1C): rule-based, no AI. After a trip, flag e.g. LTFT drifting past
    ±10 %, charging voltage < 13.5 V with the engine running, coolant hotter than this car's normal,
    a new DTC, rising misfire counts on one cylinder.
  - **Weather backfill** (after 1C): when next on Wi-Fi, look up historical temperature, humidity and
    precipitation for each trip's time and place and store it with the trip. This sends trip time and
    approximate location to a weather service; the owner accepted that. Pick a free historical
    weather API that needs no account.
  - **Trip tags and notes** (after 1C): one tap after a trip (commute, highway, loaded, hot day, A/C,
    felt rough) plus free text.
  - Maintenance, fuel-ups and odometer are **not** built into the app: the owner already keeps them in
    the ChatGPT master spreadsheet, which the later integration joins with this data.
- **Phase 2:** Honda enhanced readings (CVT, and as many other modules as
  can be verified), verified codes only.
- **Phase 3+:** keep widening coverage, e.g. phone accelerometer and anything
  else that turns out to be readable and real.
- **Later:** the master-spreadsheet integration.

### Background operation

- A **foreground service** (type `connectedDevice`, plus `location` for GPS)
  with a persistent notification showing state ("Waiting for car",
  "Logging — 14 min, 31 readings/s").
- The phone is **on battery and often not in the car**, so waiting must be
  cheap. Constant connection attempts every 20–60 s all day are not acceptable.
  Instead, the app wakes up to look for the MX+ on cheap signals that the owner
  is probably in the car, then tries to connect frequently for a while:
  - Android activity recognition reporting "in vehicle" (works offline on a
    phone with Google Play services), and
  - the phone connecting to the car's own Bluetooth (if the owner pairs the
    phone with the Fit's audio system; optional, set up in Settings), and
  - a slow background fallback attempt (on the order of every 5–15 minutes)
    so a trip is not missed entirely if the other signals fail.
  Builder picks the exact mechanism (e.g. activity transitions API, a
  Bluetooth connection broadcast, WorkManager) within Android's
  background-start rules.
- **Target:** connected and logging within about a minute of the engine
  starting, so the cold-start/warm-up period (valuable for trend analysis) is
  captured. Waiting-state battery cost should be small enough not to be
  noticed (builder should measure it in Phase 1).
- A **"Start logging now"** action (notification and Live screen) is a
  fallback if auto-detection is slow. Normal drives should not need it.
- The MX+ only accepts a connection when it is awake (car on / recently on).
- A one-time setup flow asks for Bluetooth, location (including background),
  and notification permissions, and guides the owner to exempt the app from
  battery optimization.

### Trip lifecycle

- **Start:** connected, adapter initialized, and the engine ECU reports
  RPM > 0. A trip begins; discovery and once-per-trip reads run first.
- **During:** polling per tiers. A brief engine stop (e.g. auto idle-stop, a
  stall) does not end the trip.
- **End:** RPM = 0 or no ECU response for a sustained period (builder picks;
  on the order of 30–60 s), or the Bluetooth link drops and does not come back
  within that window. On close: final once-per-trip reads if the ECU still
  answers, compute summary, disconnect, and let the adapter sleep.
- **Missed driving:** at each trip start, compare odometer (if supported) or
  the car's distance counters with the previous trip's end. A jump means the
  car was driven without the phone; record it as an "unlogged driving" event
  with the distance, so the history shows the gap instead of hiding it.
- A trip with almost no data (e.g. engine started for under a minute) is still
  kept and flagged as short; it is not silently dropped.

### Data model

Stored in an on-phone SQLite database (Room is the builder's call). Values are
stored in the units the car reports (metric/SI) and converted only at export.

- **trip** — id, start/end time (UTC and local offset), VIN, odometer if
  available, app version, adapter firmware/ID string, list of supported PIDs
  found, close reason, short-trip flag.
- **sample** — trip id, timestamp (ms, monotonic-corrected wall clock), source
  (ECU header / `GPS` / `ADAPTER`), parameter id, numeric value, raw hex
  (for undecoded or debug). Long ("tall") format so new parameters never need a
  schema change.
- **event** — trip id, timestamp, type (connected, disconnected, adapter error,
  ECU timeout, `NO DATA` streak, reconnect, app restart), detail.
- **once_per_trip** — trip id, kind (DTC stored/pending/permanent, readiness,
  Mode 06 test, Mode 09 counter), code/test id, value, limits.
- **trip_summary** — one row per trip (see below).
- **poll_stats** — per trip: achieved rate per parameter, request failures.

### Trip summary (one row per trip)

At minimum: date/time, duration, distance (from vehicle speed integration;
GPS distance alongside), moving vs idle time, avg/max speed, avg/max RPM,
coolant temp at start and max, time to reach operating temperature, avg
short and long fuel trims (overall and at idle vs cruise), avg/max engine load,
avg/max intake air temp, ambient temp, barometric pressure, control-module
voltage before start / during / min, fuel level start/end, fuel used and
average fuel economy (from MAF, stoichiometric estimate), trouble-code count
and codes, readiness status, max catalyst temp, data-quality figures (achieved
sample rate, gap count, longest gap). Builder may add more; each column must
come from logged data, never a constant.

### Export ("AI-ready bundle")

**Main export: one Excel workbook (.xlsx)** containing everything, as the
owner prefers a single file. Sheets:

1. `README` — the data dictionary (same content as `README.md` below), so the
   file explains itself to an AI or a person.
2. `Trip Summary` — one row per trip.
3. `All Readings` — every logged parameter for every trip, **one row per
   second**, columns: trip id, timestamp, then one column per parameter with
   unit in the header (including GPS). Readings polled faster than once a
   second are averaged into that second (documented in README); a cell with no
   fresh reading that second is left empty. If a sheet approaches Excel's
   1,048,576-row limit it continues on `All Readings 2`, etc.
4. `Codes & Tests` — all once-per-trip results.
5. `Events` — connection and data-quality events.

Every individual reading at its full rate (several per second for fast
readings) does not go in the workbook: at full rate it would hit Excel's row
limit within weeks and make the file too large for AI uploads. Those stay in
the database and in the full zip export below. If the selected date range
would make the workbook too large, the app offers to split it into one
workbook per month.

**Full export (.zip)**, also one button: the workbook above plus the files
below. One button exports a date range (default: everything) as a **.zip** shared via
the Android share sheet (to Drive, email, files, USB, etc. once on Wi-Fi):

- `trips_summary.csv` — one row per trip; small enough to hand an AI whole.
- `trips/<start-time>_<trip-id>.csv` — per-trip detail with **every individual
  reading at full rate** (no averaging): timestamp, parameter, value, unit,
  source. Nothing carried forward or filled in.
- `codes_and_tests.csv` — all once-per-trip results (DTCs, readiness, Mode 06).
- `events.csv` — connection and data-quality events.
- `README.md` — a data dictionary: what the car and adapter are, every column,
  its unit, source PID, tier/expected rate, how summary fields are computed,
  and how gaps are represented. Written so an AI given only the zip understands
  it.
- Optionally the raw SQLite database file, for completeness.

Export units: US customary (°F, mph, miles, psi, gallons, mpg) with the unit in
the column name. CSV is plain RFC 4180, UTF-8, ISO-8601 timestamps.

### Screens

- **Live:** big status line (Waiting / Connecting / Logging + trip duration),
  a short list of key readings (speed, RPM, coolant, fuel trims, voltage), the
  achieved readings-per-second and any active trouble codes. Then a scrollable
  list of every parameter currently being polled with its latest value and age.
  Dark, large text, nothing to tap while driving.

  ```
  ● LOGGING   23 min   34 readings/s
  58 mph   2,140 rpm   192 °F coolant
  Trim  ST +0.8%  LT +1.6%    14.1 V
  No trouble codes
  ─────────────────────────────
  Engine load         34.1 %    0.2 s
  MAF                 14.9 g/s  0.2 s
  ...
  ```
- **Trips:** list of trips (date, duration, distance, mpg, codes flag); tap for
  that trip's summary. Export button here.
- **Settings/Setup:** choose paired adapter, permissions and battery-optimization
  walkthrough, imperial/metric display, a diagnostics view (raw adapter log for
  troubleshooting), delete data.

## Left to the builder

- Architecture inside the app, libraries (e.g. Room, Jetpack Compose,
  coroutines), and project structure.
- Exact tier membership and rates after measuring the real car; reconnect
  intervals; trip-end timeouts.
- If the MX+ is ever needed by another tool: a "Pause logging" action in the
  service notification that releases the adapter until resumed (or until the
  next trip), recorded as an event so the gap is explained. (Builder's call
  made by the designer, not asked of the owner.)
- Exact summary columns beyond the minimum list.
- Test strategy. Protocol parsing and decoders must be unit-tested against
  recorded/real adapter responses, including multi-frame and error responses.
  A recorded-response "replay" mode for testing is fine **only** in debug
  builds, and replayed data must never enter the real database.

## Owner decisions for the v1 build (2026-11-21, after reviewing the master workbook)

These override earlier text where they conflict.

- **One build:** 1A (trip recording), 1B (hands-free start) and 1C (exports, backups with restore) are
  built together and released once as v0.2.0, with no intermediate test release.
- **Export units are metric** (km, km/h, °C, kPa, L, g/s, V) with the unit in each column name, matching
  the owner's master workbook. Screens still default to US units.
- **Workbook-matching sheets:** the Excel export adds `OBD Vehicle Health` (same 50 columns and order as
  the master workbook, one row per trip, Drive ID `yyyy-MM-dd HH-mm-ss` in the trip's local time) and
  `OBD Metrics` (same 15 columns, one row per trip and reading). CVT and torque-converter columns stay
  blank until Phase 2. "Warm" fuel trims use the workbook's rule: coolant ≥ 70 °C and RPM > 500, both
  readings at most 10 s old.
- **Optional owner-entered odometer:** an "Odometer now" entry on the Live screen, stored with time and
  UTC offset and marked owner-entered. Trips get a start/end odometer only from a reading entered close
  to the trip; never extrapolated. Readings are also exported on their own sheet.
- **Time zones:** each trip stores its UTC offset and zone at start; local times in exports use them.
- **Battery:** after a trip ends, or when the engine never starts, the app disconnects after 3 minutes
  of engine off so the car and adapter can sleep.
- **Fuel estimate** uses MAF with the commanded equivalence ratio (PID 44) and zero during deceleration
  fuel cut; it is labelled as an estimate (`fuel_used_est_l`) to be checked against full-to-full fill-ups
  from the workbook.
- **Backups** go to `Download/FitLogger/backups/` on the phone (the owner copies them off by USB); exports
  go to `Download/FitLogger/exports/` and the share sheet.
- The master workbook contains personal data and is never committed to the repository.
