# Fit Logger — handoff (read this first in a new session)

Last updated 2027-01-02: **v0.6.0** (Faster recording trial, detailed export, smarter warnings, fault code meanings, backup sharing and storage warning; see "v0.6.0" below; `VERSION` 0.6.0). Before it, 2026-12-31: **v0.5.9** (export date selector, fuel estimate × 1.10, see "v0.5.9" below). Before it, 2026-12-30: **v0.5.8** (cluster temperature now °C, range converted from miles, see "v0.5.8" below; `VERSION` 0.5.8). Before it, 2026-12-29: **v0.5.7** (13 more cluster blocks recorded, new decoded channels, see "v0.5.7" below; `VERSION` 0.5.7). Before it, 2026-12-24: **v0.5.6** (diagnostic events for late starts, see "v0.5.6" below; `VERSION` 0.5.6). Before it the same day: **v0.5.5** (export fix: "Small files for uploading", see "v0.5.5" below; `VERSION` 0.5.5); the owner runs it and its first export is analysed in "First drive data from v0.5.3 and later". Before it, 2026-12-21: **v0.5.4** (Full module scan, to be run later, no hurry; `VERSION` 0.5.4; owner steps `docs/superpowers/v0.5.4-owner-checklist.md`; see "v0.5.4" below, which also has the first scan results from the car). The owner's phone runs **v0.5.3** (more data: phone sensors, battery voltage while cranking, "Listen to the car" bus test, Module scan; `VERSION` 0.5.3; built the same evening with parallel subagents, each piece reviewed, then a final review). The owner asked for it after v0.5.2 was checked; their way back is a v0.5.2 backup on their own storage (uninstall, install v0.5.2, Restore from backup; no DB schema change in v0.5.3, still version 4). Restore only the pre-v0.5.3 backup into v0.5.2: v0.5.2 reads the new scan kinds `modules` / `listen` as a standard Honda scan. Owner steps: `docs/superpowers/v0.5.3-owner-checklist.md`. v0.5.2 (Dashboard rework) and v0.5.1 (Dashboard, lost-link search) are below.
GitHub billing is still unfixed; CI and releases run because the repository is public. See "Next".

## v0.6.0 (faster recording trial, detailed export, smarter warnings, code meanings, backups; 2027-01-02)
The owner asked for "all" of the six larger features (2027-01-02). Four needed nothing from them and are in this
version; two wait for the owner (see the end of this section).

- **How fast the app really records (measured, trip 78, 5,447 s, from the export's OBD Metrics sheet):** FAST readings
  (rpm, speed, MAF, load, MAP, timing, throttle, pedal, lambda, O2) 2.90 per second; MEDIUM 0.84/s; SLOW 0.07/s;
  CVT and wheel-speed blocks 0.80/s; phone sensors 1.0/s; GPS 0.89/s; air conditioning, brake pressure, air-fuel ratio
  about 0.14/s; fuel tank 0.06/s; odometer, range, outside temperature 0.02/s. The export averaged all of it to one
  row per second.
- **Where the time goes (module scan transcript, 38,187 requests):** a request takes 52 ms (median). The car's answer
  is there after 23 ms; the adapter then waits about 32 ms (p10 26, p90 38) for further answers before it gives its
  prompt. The app itself adds about 1 ms. So about 60 % of every request is the adapter waiting for answers that do
  not come. The app's Bluetooth read loop polls every 5 ms (`BluetoothSppTransport.POLL_MS`) and is not the cause.
- **Tried and dropped: "fast core"** (read rpm, speed, MAF, MAP, throttle and pedal every round, the rest of FAST twice
  a second). In a simulation with the car's real reading list it gave the core +21 % (70 → 85 rpm samples in 30 s) and
  cost the other FAST readings 26 %: the Honda blocks take half of all time and MEDIUM 15 %, so splitting FAST only
  moves time around. Not shipped; the code was removed.
- **Faster recording (Settings, "Faster recording (trial)", off by default; `RecorderConfig.quickReplies`,
  `record/QuickReplies.kt`). NOT TRIED ON THE CAR.** An ELM327-style adapter accepts one hex digit after a request: the
  number of reply lines to wait for; it then answers at once instead of waiting. With the switch on, a Mode 01 or Mode
  22 request is first sent plain; once its reply was one complete positive answer to that request (1 to 15 lines, all
  from the module addressed), later sends carry that line count (`010C0D...3`, `2226119`). The digit goes to the
  adapter only; the car is asked exactly the same. `CommandGuard` allows the digit only after a Mode 01 or Mode 22
  request that passes on its own (`withLineCount`). Safety, checked on every counted reply (`TripRecorder.exchange`):
  - not one complete positive answer to its own request, as long as the plain answer was (cut short, a refusal, a
    "please wait", another request's late answer; a Mode 01 answer must also name every PID asked for): dropped, never
    stored; the request is asked plain again; the app waits 100 ms; event `quick_reply_dropped`. Three drops: no
    more counts on that connection (`quick_replies_off`).
  - no data reply at all to a counted request (`?`, NO DATA, an error, a timeout): `?` ends the counts at once;
    otherwise the count is forgotten, a request that fails counted twice with no counted reply in between stays plain
    (`quick_reply_failed`), and three such requests end the counts. An engine switched off (every request fails
    once) ends nothing. Found by the review: without this an adapter that rejects the digit would have made every
    trip end as "engine off" after the first plain round.
  - right but slower than the request's plain reply by over 25 ms twice in a row: that request stays plain
    (`quick_reply_slower`, written for the first five requests only). This covers an adapter that counts whole
    messages instead of lines and so waits out its timeout on multi-line answers.
  - Every trip with the switch on ends with a `quick_replies` event: requests counted, dropped, gone back to plain,
    and the average time of a counted and of a plain reply. **That event is how to judge the trial from an export.**
  With short rounds the Honda block reads pool their time share between rounds (`learningCarryMs`, at most 200 ms)
  and estimate a read at what reads have taken lately (`blockReadMs`, 10 to 50 ms); with the switch off both are
  exactly as before. Simulation with the car's reading list and 30 of 50 ms saved per request: rpm 70 → 181 samples
  in 30 s, block reads 245 → 359, priority blocks still once a second. Real gain unknown until the owner tries it.
  Whether the MX+ counts lines or messages for multi-line answers is not known; the fallbacks cover both.
- **Detailed export** (Export screen, "More detail" checkbox, off each time the screen opens): All Readings gets a row
  per fifth of a second instead of per second (`SecondBinner.bins(binMs = 200)`, `ExportManager.DETAILED_BIN_MS`),
  time shown with thousandths (`ExcelDateTime(millis = true)`), file names end in `-detail`, the README sheet gets a
  "Detailed export" row. Works for every trip already recorded. Small files then hold 13,333 s of driving each
  (`DETAILED_SMALL_FILE_SECONDS`, a third of the normal 40,000): an estimate, no real detailed export has been
  measured yet. The Full zip is unchanged (its per-trip CSVs always had every reading).
- **Coolant warning no longer fires in traffic jams.** New summary number `coolant_max_at_speed_c`: the hottest
  coolant reading once speed had stayed at 40 km/h or more for 120 s (`TripSummarizer.AT_SPEED_*`; summary `VERSION`
  4 → 5, so the app recalculates stored summaries once after the update). After-trip rule: above 104 °C at any speed
  (was 108; 8 °C above the 96 °C the fan lets it reach in a crawl), or `coolant_max_at_speed_c` above the median of
  that figure over the last 30 warm trips that have it + 8 °C (needs 10 such trips; the rules now get the last 100
  trips as history, `WarningService.HISTORY`, because short and slow trips do not count). The old rule compared the
  trip's overall maximum and fired twice on long crawls (96 and 92 °C against 83 + 8). Less sensitive than before
  between 97 and 104 °C in slow traffic or on trips that never hold 40 km/h for two minutes: there only the 104 °C
  limit and the live 113 °C alert apply. Warnings already stored are not re-evaluated.
- **CVT fluid warning (new rule `cvt`):** after trip above 110 °C, live at 120 °C or more for 20 s. Both limits are
  the app's own, not Honda's: set above the 98 °C this car reaches in slow traffic (95 to 96 °C on motorway climbs).
  Honda's own limit is not known to us; say so if asked.
- **Charging warning: unchanged.** It waits for the owner's battery and charging test (the voltage swings 10.1 to
  16.3 V, and P0685 was pending at two starts on 2026-12-30).
- **Fault code meanings** (`pids/DtcMeanings.kt`, resource `pids/dtc-meanings.tsv`, 8,567 generic P and U codes from
  OBDex, https://github.com/foerbsnavi/OBDex commit 143c98a, data CC0 1.0; credit in the new `README.md`). Shown on
  the Live screen, in the trip detail, in the new-code warning and as a `meaning` column (last) in Codes & Tests.
  Maker-specific codes (P1, P30–P33, U1/U2) say "no built-in meaning (maker-specific code)". Body and chassis codes
  (B, C) were left out on purpose: the source is new and their titles could not be cross-checked. A helper compared
  469 P codes with a second list: differences were wording only.
- **Backups:** a Share button per backup and "Share this new backup" / "Share latest backup" on the Backups screen
  (the file already in Downloads goes to the share sheet). **Storage:** at each trip start the free space is checked
  off the recording thread: LOW under max(1 GB, 2 × database), CRITICAL under max(300 MB, database / 2); a
  notification, a red card on the Trips and Backups screens, one `low_storage` event.
- **Google Drive:** the owner has a Drive folder for the app with an "APK" and an "App Exports" subfolder. The Drive
  connector cannot upload files over about 7 MB (the APK is 23 MB) and cannot bring the 14 MB workbooks into a
  session, so APKs go by the GitHub link and exports by upload in the chat.
- **Learning test extended for the dashboard** (Live screen → Learning test, now 14 groups, about 20 minutes): 13 new
  `dash_` steps before the final idle (parking brake, driver's door, seat belt, turn signals, hazards, wipers; 20 to
  30 s each, `app/.../honda/GuidedTest.kt`). While a test runs the cluster's blocks are read every round instead of
  every one or two minutes: `RecorderConfig.clusterBoost`, true for 120 s after each marker
  (`TripService.learningTestUntil`), `ClusterSchedule.next(boost = true)` makes every block due after 5 s and drops
  the 2 s gap; in the simulation each block then comes round at least twice per half minute and the once-a-second
  blocks keep their turn. Only with Honda learning on. This is the "parked switch test" for the unknown dashboard
  readings, and it also re-covers A/C, lights and brake for `ac_pressure`, `air_fuel_ratio`, `brake_pressure`.
- Checks: `:obd-core:test :app:testDebugUnitTest :app:assembleDebug` exit 0 (874 tests). Independent review (one
  round, before the Learning test change): no critical finding; one important (the missing fallback above, fixed and
  tested), two minor (the Mode 01 answer check and the coolant trade-off, both tightened as described). The fixes and
  the Learning test change were not reviewed again. **Nothing in this version has run on the phone or the car.**
- **Waiting for the owner:** (1) try Faster recording on a normal drive, then export (normal export is enough; the
  Events sheet has the `quick_replies` line); (2) the Full module scan, run to the end while parked with the engine
  running (for battery current and the other computers); (3) the extended Learning test, run once parked with the engine running and Honda
  readings on, then an export of that day (the unknown dashboard readings are the `did_70xx` rows of the Full zip's
  per-trip CSV, the steps are `learning_marker` events); (4) the battery and charging test result.
- **More ideas given to the owner on 2027-01-02, none built, none chosen yet:** fault snapshot (freeze frame, mode
  02), parked battery log, unrecorded-drive detector from the odometer gap, driving events (hard braking), soft-tyre
  check from wheel speeds, service reminders (oil every 5,000 miles), cost per trip, trip notes, self-tuning fuel
  estimate.

## v0.5.9 (export date selector, fuel estimate calibrated, range confirmed; 2026-12-31)
- **Export screen:** the month list is gone. Three shortcuts (All, Last 7 days, Since last export) and two date
  buttons (From, To) set an `ExportRange` of trip **start** times, so a drive past midnight stays whole
  (`export/ExportRanges.kt`). Both picked days count in full, by the phone's time zone. A preview line shows trips,
  total length and rows before exporting (`ExportManager.preview`). "Small files", "One workbook per month" and
  "Include database file" are unchanged.
- **Since last export:** the app remembers the start of the newest trip up to which everything was exported
  (`export_newest_trip_start_ms` in the app prefs, saved after all files were written). It only moves forward, and
  it stays put when an export leaves out trips between the marker and its own first moment, so those are still
  offered. The screen opens on it when it holds a new trip, else on All. The owner had been re-exporting every trip
  each time (59 trips, 4 to 5 files).
- The screen's choice is one `ExportChoice` (range plus the two days shown), null until the trips are read; nothing
  can be tapped before that. Both came from the independent review, which also noted (not changed): an export made
  while old summaries are still being recalculated holds the old fuel figures for those trips; a trip stamped by a
  wrong, future phone clock would pin the marker.
- **Fuel estimate × 1.10** (`TripSummarizer.FUEL_CALIBRATION`, summary `VERSION` 4 so old trips are recalculated at
  app start). Six tanks, full to full, every kilometre recorded (pump litres from the owner's fill-up list against the
  sum of the trips' uncalibrated estimates):

  | Tank ending (km) | Pump L | Estimate L | Low by |
  |---|---|---|---|
  | 140,487 | 27.44 | 24.35 | 11 % |
  | 140,928 | 26.27 | 24.63 | 6 % |
  | 141,354 | 26.87 | 24.12 | 10 % |
  | 141,594 | 16.59 | 15.47 | 7 % |
  | 142,013 | 30.01 | 26.65 | 11 % |
  | 142,518 | 32.10 | 28.90 | 10 % |
  | all six | 159.28 | 144.12 | 9.5 % |

  The earlier "19 % low" tank included drives that were not recorded and does not count. Check the factor again
  after more tanks, and on short cold trips in particular (all six tanks are mostly motorway).
- **`fuel_tank` confirmed against the pump:** reading before the fill plus litres added = 39.6 L and 40.5 L (40 L
  tank). It stops at 37.2 L: after both fill-ups it stayed there for the first 48 km. Do not use it to measure fuel
  used on a trip that starts with a full tank.
- **`range_car` confirmed as miles:** 362 after a fill-up, 46 after the next 504 km (313 miles).
- **Outside temperature** again tracked intake air (r 0.94 and 0.95 on the two long drives, 1.3 °C lower).
- **Electrical, 2026-12-30/31:** no more long stretches at 12.3 V, but one-second peaks above 15 V continue at steady
  motorway speed (71, 36 and 23 on three drives, up to 16.0 V), three idle dips down to 10.1 V, cranking minimum 5.8
  and 7.5 V. **Pending P0685** (ECM/PCM power relay control circuit) at the two trip starts of the evening of
  2026-12-30, gone the next afternoon; nothing stored or permanent. The owner was told to have battery and charging
  tested and to mention the code.
- Warm LTFT averaged -11.4 % on a 25 minute idle (trip 79; the after-trip rule's limit is 10 %); -2 to -3 % on the
  motorway. Idle-only trips have read -7 to -12 % since mid December. Watch it.
- The owner made a Google Drive folder "Fitlogger" (App Exports, APK). The Drive connector can list it and upload
  into it, but cannot bring 14 MB workbooks into a session, so exports still arrive as chat uploads.
- Not checked on the phone.

## v0.5.8 (cluster formulas corrected from the first v0.5.7 export, 2026-12-30)
Export of 2026-12-30 (trips 20 to 78; only trip 78, 133 km of motorway, ran v0.5.7):
- **Outside temperature** (`7028`) is in °F: 55 to 67 raw while intake air read 16 to 21 °C; converted it tracks
  intake air with r 0.91 and sits 1.5 °C lower. Now stored in °C and marked confirmed.
- **Fuel in the tank** (`7029`): 37.2 L at the start with the fuel level PID at 92.94 % (× 40 L = 37.2), 29.6 L at the
  end with the PID's median at 76.3 % (30.5 L; the PID swings by ±10 %). Smooth, 15 s apart. Marked confirmed.
  37.2 L was the highest value and 92.94 % is the PID's highest on every trip, so both seem to stop at the same
  "full" mark: a brim-full tank is not visible. Still worth one check against a pump receipt.
- **Range** (`702A`): 319 → 259 raw. As km that is 8.6 km per litre in the tank (11.6 L/100 km), which this car never
  averages; as miles, and with Honda's usual reserve, it fits about 6 L/100 km. Now converted from miles to km and
  **still unconfirmed**: the owner was asked to compare it with the dashboard once.
- **Fuel estimate:** 7.61 L for trip 78 against a 7.6 L drop of `fuel_tank`. One trip only; the pump comparison of
  2026-12-24 (estimate 9 % low) still stands until more tanks are compared.
- **Reading rate unchanged:** seconds with an rpm value 99.4 % (99.3 to 99.6 % on comparable v0.5.6 trips), with
  wheel speeds and CVT temperature 80.0 % (80.5 to 81.2 %); `values_per_s` 71.9 against 73 to 77.
- `ac_pressure` (median 926 kPa with the clutch on, 483 off), `air_fuel_ratio` (median 14.65) and `brake_pressure`
  (0 for 86 % of samples, max 8,300 kPa, a few samples at -100) look plausible and stay unconfirmed.
- **Charging voltage changed on 2026-12-23.** Trips 20 to 46: engine-running median 14.2 V, at most 2 % of samples
  under 13 V, never above 14.7 V. Since trip 47: stretches of minutes at 12.2 to 12.4 V (trip 53 57 % of samples
  under 13 V, trip 67 84 % including the first three minutes after a 15 °C cold start, trip 69 36 %), single samples
  down to 10.3 V at idle, and peaks of 15.5 to 16.3 V (trips 47, 52, 66, 69, 78). Either Honda's low-charge mode
  showing for the first time now that long drives have filled the battery, or a charging fault (alternator
  regulator, a connection, the weak battery: cranking minimum 5.4 to 8.1 V). The data cannot tell which; the owner
  was told to have battery and charging tested. The live "charging" warning fired twice (trips 67, 69). If the test
  is clean, teach that rule about the low-charge mode.
- CVT fluid reached 95 °C on trip 78 on two motorway climbs (545 s at 90 °C or more) with coolant at 85 °C or less;
  same pattern as trip 52. A CVT warning limit must sit above this.
- No odometer gap of 2 km or more between trips since trip 46. v0.5.7 was installed with the engine running, which
  cut trip 77 short ("interrupted"); trip 78 started 15 s later.

## v0.5.7 (the cluster's other blocks, and decodes from the public database)
- **Why:** the owner wants everything the public OBDb Honda Fit data lists to be recorded (see the next section).
- **Cluster reads:** `HondaBlocks.CLUSTER_DATA`, the 13 identifiers besides the odometer that answered positively in
  the full cluster scan of 2026-11-25: 7029, 7028, 702A, 7010, 7012, 7020, 7021, 702B, 7068, 70A8, 70C0, 70C1, 70C2.
  `ClusterSchedule` (replaces `OdometerTimer`) picks one block per round: odometer every 60 s, 7029 every 15 s, 7028
  and 702A every 60 s, the rest every 120 s; never-read blocks first, in catalog order; at least 2 s between two
  cluster reads (`MIN_GAP_MS`), so the first pass takes about 28 s and the once-a-second blocks keep their turn; three
  misses in a row put a block on a 5 min wait. With learning off only the odometer is read, as before.
- **New decoded channels** (derived from the raw blocks at export time, never stored, so a corrected formula also
  corrects old trips). Confirmed on this car: `odometer_engine` (2660 b43-45), `ac_clutch` (2610 b32 bit 1).
  Marked unconfirmed in the README sheet: `ac_pressure` (2613 b15-16, kPa), `air_fuel_ratio` (2611 b8-9 × 29.4 / 65535),
  `brake_pressure` (4005 (b7-8 − 25) × 100, kPa), `fuel_tank` (7029 b12-13 / 100, L), `range_car` (702A b12-13, km),
  `outside_temp_cluster` (7028, 12 bits signed, unit "deg": °C or °F as the dashboard shows). The Live screen's
  "All values" list shows them with " (unconfirmed)" after the name (`liveValueLabel`); the dashboard, the Car group,
  warnings and trip summaries do not use them; they appear as All Readings columns.
- **Done in v0.5.8 (see above), except the range.** Originally: check `fuel_tank` against the fuel level PID and a fill, `range_car`
  against the dashboard, `outside_temp_cluster` against intake air at a cold start and the weather (that also settles
  °C or °F); then set `confirmed` or fix the formula. Check `values_per_s` did not drop by more than a few percent.
- **Not added:** database identifiers this car refused in a scan (engine 2666, E82A; steering 3004, 3008; SRS 0006;
  cluster 7060, 7061, 70A0, 70A1, 70A4, 70A9, 70C3; cluster 7090 is security locked; module 26 does not exist here).
  Never scanned on this car, so unknown: VSA E600, E602 and SRS 8000, 8001, 8003, 8005, 8010. The Full module scan
  (v0.5.4) covers them; add what answers. The database has only raw bytes for these, no meaning.
- **Second site the owner found** (csselectronics.com vehicle DBC lookup): the same OBDb data converted to DBC files
  for that company's loggers; nothing new for the Fit. Its other-Honda files gave the 702A range formula.
- The owner does not want an in-app command terminal (asked 2026-12-29); scans stay the way to test new identifiers.
- Not checked on the phone.

## Public Honda Fit database (OBDb / Pelican), compared 2026-12-29
The owner found https://pelican.clutch.engineering/cars/honda/fit. Its data is the public repository `OBDb/Honda-Fit`
(file `signalsets/v3/default.json`, licence CC BY-SA 4.0, crowd-sourced from other drivers; its README asks anyone
building with the data to get in touch at obdb@clutch.engineering). Its 2019 test cases cover the same modules and
identifiers our scans found (0E, 28, 53, 60), which independently supports our catalog. Its bit index counts from the
first byte after `62 DD DD`, like our byte numbering. Checked against the raw blocks of trips 10–18:

| Reading (OBDb) | Block, bytes | Result on this car |
|---|---|---|
| Odometer in the engine computer, km | 2660 b43-45 | CONFIRMED: 138,890 → 138,990 across trips, 138,983 when the cluster read 138,983 |
| Run time, s | 2660 b46-47 | CONFIRMED (we had it; r 1.000) |
| Cluster odometer | 7022 b6-8 | same bytes as ours (OBDb labels it miles; this car reads km) |
| Brake switch | 4004 b15 bit0 | same as ours |
| Brake pressure, `raw − 25` bar | 4005 b7-8 | same offset as ours (25 released); 0 at rest, 10–50 in normal stops, max 102. The unit (bar) is OBDb's claim, not measured here |
| A/C clutch | 2610 b32 bit1 | CONFIRMED: on only in the `ac_on` and `loads_all_on` steps of the parked test |
| A/C pressure, kPa | 2613 b15-16 | LIKELY: 590–790 off, up to 1,037 with the compressor on |
| Air/fuel ratio, `x × 29.4 / 65535` | 2611 b8-9 | LIKELY: median 14.66, r 0.58 against the lambda PID |
| Misfire counters per cylinder | 2663 b34-41 (cyl 1–4) | PLAUSIBLE: 0 in almost every read, 1–2 a few times (most often cylinder 4). No fault codes. Meaning not provable without a real misfire |
| Misfire counters, second set | 266C b6-9 | UNCLEAR: small values 0–7 that are often non-zero; do not present as misfires |
| Knock control, VTC duty | 2662 b10, b28 | PLAUSIBLE ranges (0.11–0.31; 0–100 %), no reference |
| Generator %, active cylinders, commanded ratio, gear | 2610 b23, 2615 b50, 2661 b8-9, 2612 b46 | always 0 here: not valid for this car |

Not checked (the app does not read them; they need one read from the car): cluster `7029` b12-13 / 100 = fuel level
in litres, cluster `7028` (12 bits from b16 low nibble) = outside air temperature (°F up to 2019 per OBDb), cluster
`7060` maintenance items (OBDb marks it debug; our full cluster scan did not get a positive answer for it).
v0.5.7 added most of this (see above). Credit OBDb (CC BY-SA) where its formulas are used.

## v0.5.6 (why a start was caught late: diagnostic events)
- **Why:** one start was caught about 12 minutes late (19 km unlogged, see "One late connect lost 19 km" below) and the
  export could not say why. The owner does not remember whether the phone was plugged in late.
- **What:** three new event types, written with no trip id, and nothing else. Recording and the start rules are
  unchanged.
  - `auto_start`: a trigger that can start a search arrived and what the policy decided: `plugged in: search 180 s`,
    `in vehicle: search 900 s`, `car Bluetooth: ...`, `plugged in: ignored (on Wi-Fi)` (also `paused`, `scan running`,
    `this plug-in already counted`), `in vehicle: already connected`, `left the vehicle: asked to end the watch` / `search stopped`. The 15 min timed
    check is not written. The same "ignored" line is written at most once an hour (`shouldLogAutoStart`).
  - `adapter_found`: once per session, `attempt 2 after 21 s; search of 900 s` (or `single attempt (timed check)`,
    `manual start`).
  - `session_ended`: for a session that had a link: `watch ended (left the vehicle or car Bluetooth off)`,
    `adapter lost`, `engine off too long`, `paused`, `stopped`, each with `trip recorded` / `no trip`.
- **How to read the next late start:** find the `session_ended` after the stop, then the first `auto_start` after it.
  A `plugged in` line that comes late means the plug-in (or its job) was late; an `in vehicle` line first means the
  plug-in never fired; `ignored (on Wi-Fi)` means the phone was on Wi-Fi in the car (a hotspot counts as Wi-Fi).
- Not checked on the phone.

## v0.5.5 (small export files)
- **Why:** with the phone sensors (v0.5.3) and long drives, one Excel workbook passed the 30 MB upload limit of the chat
  the owner uses to hand over exports, and the Export screen offered nothing smaller than a month.
- **What:** Export screen checkbox "Small files for uploading", shown and on by default when the range has more than
  `ExportManager.SMALL_FILE_ROWS` (40,000) estimated All Readings rows. The workbook is then written as several files
  `fit-logger-<stamp>-partNofM.xlsx`, cut at trip starts (`ExportManager.splitRanges`; a trip is never split, the
  ranges together export exactly what one workbook would; a part looks for its trips' events up to the whole
  export's end, `tripEventsToMs`, so an event written long after its trip is not lost). All Readings is nearly the whole file: about 280 bytes per
  row compressed before the phone columns (49,301 rows = 13.7 MB). 
- **Checked on the phone 2026-12-24:** the owner's first v0.5.5 export came as 3 parts of 11.3, 16.3 and 11.1 MB
  (34 trips). Measured size with the phone columns: **about 420 bytes per All Readings row**, so a 40,000-row part is
  about 17 MB. Only a single trip longer than about 19 hours could pass 30 MB.
- Only the Export screen and `ExportManager` changed; trip recording is the same as v0.5.3 / v0.5.4.

## First drive data from v0.5.3 and later (trips 42–53, read 2026-12-24)
Twelve trips, 1,419 km on the car odometer, mostly long highway drives. No codes, no link losses, 65–77 values/s on the long trips,
one 5.7 s gap in total.
- **Phone sensors work.** Acceleration, gyro and peak linear acceleration are in 100 % of the rows of every trip;
  gravity magnitude is 9.8 m/s² as it should be. Phone battery, temperature, charging and thermal state come about
  every 15 s (7 % of rows) and read sensibly (thermal state always 0). The phone sits differently on each trip, so the
  x/y/z axes are the phone's, not the car's.
- **Crank watch works when the app is already connected at the start** (6 of 12 starts; the others log
  "not seen: engine already running" because the app connected after the engine started). Readings: before the start
  10.9–12.6 V, shortest dip 5.6–6.0 V on five starts and 8.0 V on one, per-second average during the crank 8.5–10.7 V.
  The 10.9 V was a cold start after about a day parked. **Not validated:** nobody has compared the adapter's fast
  voltage reads with a battery tester, so the dips are not a diagnosis. The owner was told a battery test is worth
  doing.
- **Distance: the wheel-speed distance is right; do not recalibrate it to the odometer.** At steady highway speed
  (GPS > 90 km/h, accuracy ≤ 8 m, 20,000 samples in six trips) GPS speed / wheel speed has a median of 0.996–1.000 in
  every trip. On the four trips with full GPS coverage GPS distance and wheel distance agree to 0.1 % (222.2 vs
  222.4 km). The car odometer counts **2.6 % less** than the wheels (1,419 vs 1,457 km), and standard OBD speed reads
  4.0 % below wheel speed. This replaces the earlier finding (trips 27–34, short city trips) that the wheels read
  2.4 % high: there GPS under-counted. GPS distance is short on trips where GPS dropped out (up to 16 %).
- **Charging:** 14.0–14.5 V on the cold days; on the warmer second day the car spent most of the time at 12.5–13.0 V
  (Honda's low charge mode) with dips of a few seconds to 11.3–11.9 V at low speed. No sample below 11 V while
  running.
- **The coolant warning fires in traffic jams.** Two after-trip warnings (96 and 92 °C against "normal 83 + 8"). Both
  were long crawls at 5–15 km/h: coolant cycled 86–96 °C (radiator fan range), CVT fluid reached 98 °C, intake air
  70 °C. At highway speed coolant stayed 83–85 °C and CVT fluid 79–87 °C. A CVT temperature warning must not use a
  limit near 98 °C, and the coolant rule should look at speed or use a higher limit.
- **One late connect lost 19 km.** After an engine-off stop the app logged nothing for 58 minutes and connected again
  roughly 12 minutes after the car drove off (an estimate: 19 km at highway speed; trip 46 starts at 113 km/h and is
  flagged "unlogged driving 19 km"). Every other start was caught with no odometer gap.
  **Investigated 2026-12-24, cause not proven.** What the export and the code show:
  - The session ended silently within 20 minutes of the engine-off (no `idle_disconnect` event), as after most stops:
    either the adapter went out of reach or `Decision.EndWatch` (IN_VEHICLE exit) ended the post-trip watch. Neither
    writes an event.
  - A session that recorded a trip starts the quiet hour (`AutoStartPolicy.QUIET_MS`), so `Trigger.Periodic` was
    blocked until about 2 minutes after the late connect. Only IN_VEHICLE enter, the car's Bluetooth or a fresh
    plug-in could start a search. No start was refused (no `note` event).
  - The phone's charging follows the ignition (`phone_charging` is 0 in the last sample of every trip and 1 in the
    first), so "Start when plugged in" normally fires at ignition-on. Stops of 2–6 minutes were covered by the watch
    (crank seen); stops of 6, 16 and 19 minutes and two overnight stops were picked up within about a minute.
  - Not known for the late one: whether the plug-in came late (phone carried away and plugged in after driving
    off), whether the charging job ran late, or whether IN_VEHICLE enter was what finally fired. **The export cannot
    tell, because nothing records which trigger started a search or why a session ended.** Proposed next step, not
    built: write an event when a search starts (with its trigger), when it ends without the adapter, and when a
    session ends (with the reason). Do not change the quiet hour or the watch length before that: both protect the
    car battery, whose start readings are low.
- **Fuel estimate reads about 9 % low on highway tanks.** Three full fills show in the fuel level (to 93 %); the
  owner gave the pump figures for the last two. Tank 1: 27.44 L at the pump for 501 km on the odometer (trips 47–50),
  estimate 24.35 L (11 % low). Tank 2: 26.27 L for 441 km (trips 51–52, with a one-hour jam), estimate 24.63 L (6 %
  low). Together 53.71 L against 48.98 L. Real consumption: 5.7 L/100 km on the odometer, 5.56 on the wheel distance
  (966 km). The earlier cold short-trip tank was about 19 % low, so one factor will not fit all driving.

## v0.5.4 (full module scan) and the first v0.5.3 results from the car
- **Listen test result (2026-12-21, v0.5.3, parked, engine running):** 0 frames in 15 s on 11-bit and 0 in 15 s on 29-bit
  (`ATCSM1`, `ATSP6`/`ATSP7`, `ATMA`; the engine answered `010C` just before; each window ended with `STOPPED` after the
  stop CR). The car broadcasts nothing on the OBD port (a gateway keeps its traffic inside), so listening cannot replace
  polling. That idea is closed; more readings per second can only come from rebalancing the poll tiers.
- **Module scan result (2026-12-21, v0.5.3):** finished in 36 min, 37,369 requests. Seven modules answer: `0E` engine,
  `28` VSA (part 57114-T5R), `30` electric power steering (39990-T5R / 53200-T5R), `53` SRS unit (77959-T5R / 77960),
  `60` meter (78109-T5A / 78100), `B0` (36161-T5R / 36160; probably the front camera, not confirmed), `EF`
  (38897-T5A / 38890; not identified). Only the engine answers `22F190`; the others reject it with NRC 31, and every
  module rejects `1A87` with NRC 11. In the smart ranges, 30 / 53 / 60 / B0 / EF answer only F100, F110, F112 and F181
  (identification); 28 also answers its known 40xx blocks (4000–4008, 4030–4039, 4070–4073). No new live data.
- **Why that is not the last word:** the smart ranges are 6,144 of 65,536 identifiers (`ScanPlan.SMART_RANGES`). The
  cluster's odometer `22 7022` lies outside them and only the full cluster scan found it.
- **Full module scan** (`ScanKind.MODULES_FULL`, db name `modules_full`, Settings → Honda scan): the wide discovery, then
  mode 22 for every identifier 0000–FFFF of every module found except the engine (the Honda scan covers it) and the
  cluster (the full cluster scan covers it), VSA `28` last. About 1 hour per module (57 ms per request on the car),
  resumable like the others. Zip `honda-full-module-scan-<date>.zip`. Only services 22 and 1A; no schema change.
- Not yet seen: an export of a drive made with v0.5.3 (phone sensors, crank voltage), and this scan on the car.

## v0.5.3 (more data)
- **Phone sensors** (`app/.../phone/PhoneSensors.kt`, Settings switch "Phone sensors", default on, read per connection): source
  `PHONE`, per-second `phone_accel_x/y/z` (m/s², phone axes incl. gravity), `phone_gyro_x/y/z` (deg/s), `phone_lin_accel_max`,
  `phone_pressure` (kPa); every 15 s `phone_battery_pct`, `phone_battery_temp`, `phone_charging`, `phone_thermal`. Started and
  stopped with GPS; kept only while a trip is open; excluded from `values_per_s`. Phone axes are not car axes: align with GPS
  heading/speed in analysis before comparing with the car's g values. Gyro is stored in deg/s, not rad/s (an exception to "store
  SI", like GPS degrees; labelled in the README).
- **Crank voltage** (`obd-core/.../record/TripRecorder.kt` wait loop, `CrankVoltage.kt`): while waiting for the engine, ATRV is
  read back-to-back (rpm still checked every 1 s; burst limited to the first 10 min of a wait; normal 2 s ATRV timeout). The
  first ATRV that gets no voltage ends the burst and the plain 2 s wait takes over ("not seen: adapter missed a voltage read"):
  after a timeout a late reply could land after the next 010C and hide the start. Settings switch "Battery voltage at start"
  (`Prefs.KEY_CRANK_WATCH`, default on, per connection) turns the burst off. On start:
  `crank_voltage` samples (last 5 s before the engine was seen running), one `rest_voltage` (median > 3 s before), event
  `crank_voltage` ("rest x V, min y V" or "not seen: ..." when the engine was already running or the watch was < 5 s). Summary
  columns `crank_voltage_min`, `rest_voltage`; `TripSummarizer.VERSION` 3 (old summaries are recalculated; their new columns are
  null). All Readings averages per second; the per-trip CSV keeps the true dip.
- **Scan screen: "Listen to the car"** (`ScanKind.LISTEN`, `obd-core/.../scan/BusListen.kt`): parked, engine running; `ATCSM1`, then
  15 s `ATMA` on ATSP6 (11-bit) and 15 s on ATSP7 (29-bit); listen-only. One window's stored text is capped at 1,000,000 characters
  (`BusListen.MAX_STORED_CHARS`, then a `(truncated)` line) to stay under Android's 2 MB cursor window. `monitor` stops reading at an early prompt (BUFFER FULL)
  without the stop CR (a lone CR would repeat ATMA). Zip `honda-listen-<date>.zip` with `bus_listen.csv`. This answers whether the
  car broadcasts on the OBD port (see Next, owner priorities).
- **Scan screen: "Module scan"** (`ScanKind.MODULES`): discovery with `22F190` plus `1A87` to every address, then the smart mode 22
  sweep of every module that answered except the engine. Zip `honda-module-scan-<date>.zip`. The STANDARD scan is unchanged.
- Checked since: both scans ran on the car (2026-12-21), and the phone sensors and the crank watch are confirmed in
  drive data (2026-12-24, see "First drive data from v0.5.3 and later").

## Dashboard (v0.5.1, reworked in v0.5.2)
First tab: status bar, this trip's fuel estimate, RPM / distance / time, coolant / CVT. The owner dropped the tank (PID 2F sloshes: ±5 points between 15 s reads, up to 40+) and the battery voltage number (the battery alarm in the status bar stays). Code: `ui/DashboardScreen.kt` (screen) and `ui/DashboardLogic.kt` (status rules, texts, staleness). Live totals come from `TripSummarizer.Live` through `LiveTotalsKeeper`, so they use the same arithmetic as the trip card. Owner steps: `docs/superpowers/v0.5.1-owner-checklist.md`.
After a lost link (reconnect window passed, trip closed as `link_lost`) the policy gets `RecorderIdle(linkLost = true)` and asks for a normal 15 min probe; the Live screen and notification say `adapter lost – looking again` until it connects or the search ends.
Not yet checked on a phone: the fit-to-width text in portrait/landscape, and that the follow-up search start is accepted after a real link loss (relies on the battery-optimization exemption, like the other auto-starts).

## What this is
An Android app (Kotlin) for the owner's **2019 Honda Fit** that logs as much real OBD-II data as
possible through an **OBDLink MX+** (Bluetooth Classic) on a **Motorola Edge 70** (Wi-Fi only, no
cellular; travels with the owner on battery). Data is exported for AI analysis outside the app and
will later be merged with the owner's ChatGPT master spreadsheet (maintenance, fuel-ups, odometer)
into one dataset. No AI inside the app. iPhone is out of scope.

## Read next
0000. `docs/superpowers/specs/2026-12-12-v050-design.md` — v0.5.0 design (built; two changes made during the build are marked in it). The owner's test steps: `docs/superpowers/v0.5.0-owner-checklist.md`.
000. `docs/superpowers/specs/2026-11-25-v041-design.md` — v0.4.1 (released): Stop searching, 3-minute plug-in search, "Start when plugged in" switch, opening the app never starts a search.
00. `docs/superpowers/specs/2026-11-23-v040-design.md` — the v0.4.0 design (released). The plan: `docs/superpowers/plans/2026-11-23-v040-build.md`. The owner's test steps: `docs/superpowers/v0.4.0-owner-checklist.md`.
0. `docs/superpowers/specs/2026-11-23-v030-design.md` — the v0.3.0 design (on the phone). Decisions behind it: `2026-11-23-v030-decisions.md`. The plan: `docs/superpowers/plans/2026-11-23-v030-build.md`.
0a. `docs/superpowers/v0.3.0-owner-checklist.md` — what the owner did to install and test v0.3.0.
0b. `docs/superpowers/v0.2.1-backlog.md` — its items were all folded into v0.3.0.
1. `docs/superpowers/specs/2026-11-21-fit-obd-logger-design.md` — the approved design (goals,
   anti-goals, data model, phases, agreed follow-ons).
2. `docs/superpowers/phase0-findings.md` — what the real car does (29-bit CAN, ECU `18DAF10E`,
   40 PIDs, ~117 values/s, PIDs 55/56 are 1 byte).
3. `docs/superpowers/plans/2026-11-21-phase1-v1-build.md` — the v1 plan (1A + 1B + 1C in one
   build, released once as v0.2.0). **Done**: all 16 tasks built, reviewed and fixed.
4. `docs/superpowers/v0.2.0-owner-checklist.md` — what the owner does to install and test v0.2.0.
5. `docs/superpowers/v1-known-issues.md` — small known issues left in v1, by area.
6. `docs/superpowers/phase0-followups.md` — Phase 0 issues and rulings (the ones fixed in v1 are marked).

## State
- `main` holds Phase 0 plus fixes, app **v0.1.4**, installed on the owner's phone and working:
  connects, discovers, polls everything, saves a raw transcript, on-screen log viewer, "Save logs to
  Downloads". Its data was Phase 0 capture only.
- Branch `claude/bold-ritchie-hmphej` holds **v1** (1A trip recording, 1B hands-free start, 1C Excel
  workbook / zip exports, automatic backups with restore). All unit tests pass and the debug APK
  builds. v0.2.0 is on the owner's phone and recording real drives. The branch still has to be
  merged into `main` (or released from the branch) by the owner.
- Owner decisions after reviewing the master workbook are at the end of the spec (metric exports,
  workbook-matching sheets, optional odometer entry, one release).
- **v0.3.0 (released).** It adds: adapter sleep (quiet hour and
  back-off), start on plug-in, a 20-minute watch after a trip, `engine_off` close reason, GPS and damaged-database
  fixes, the exact read-only command guard, after-trip warnings and three live alerts, Open-Meteo weather on Wi-Fi,
  trip tags and notes, the resumable Honda scan with its zip file, and database version 2 (additive migration). All
  unit tests pass and the debug APK builds; `APP_VERSION=0.3.0` gives versionCode 300. Not yet tested on the phone.
- **v0.4.0 (released).** It adds: Bluetooth retried every second at first
  (3 min per probe window; 1 s through the 30 s link-loss reconnect) with the working socket method remembered,
  separate **Start logging now** and **Pause logging** buttons (Pause asks first) and a "Connecting… try N" status, the
  car-Bluetooth guard (the trigger can no longer be the OBD adapter), **Honda learning** (raw `did_XXXX` blocks from the
  engine and stability-control modules stored as ordinary samples with empty value and the data bytes in `raw`, scheduled
  by a learning scheduler with a 50 % time budget, 90 % while stopped, standard fast tier kept at 1 per second or
  better; Settings switch, on by default), the guided parked **Learning test** (13 steps, `learning_marker` events), the
  **Full cluster scan (odometer search)** (module 60, every identifier, about 75 min), scan VIN fix, echo checks for
  Modes 19 and 1A, watch-end race fix, note flush on background, and probe after a refused scan. Database version 3
  (additive `scan_run.kind`). Trip profile now allows Mode 22 with exactly one 2-byte identifier from the committed
  catalog (`HondaBlocks`). `VERSION` 0.4.0 gives versionCode 400. Installed on the owner's phone and working.
- **v0.4.1 (released).** See its design above. `VERSION` is `0.4.1` (versionCode 401).
- **v0.5.0 (built, PR #9, not yet released).** `VERSION` 0.5.0 (versionCode 500). It adds:
  - Honda decoder (`HondaDecoder.kt` in `obd-core`): CVT fluid temperature (unconfirmed until v0.5.2; see below), CVT pulley speeds and ratio,
    torque-converter slip, input shaft speed, converter speed ratio, four wheel speeds + average (raw × 1.60, measured
    against GPS), selector P/R/N/D/L, and the car odometer from the cluster (module 60, `22 7022`). Decoding happens from
    the stored raw blocks whenever they are used, so old trips gain the values too.
  - Reading: priority blocks 2301, 2322, 4004 about every 1 s; the car odometer is read at trip start then every 60 s
    (not on slow-timing trips); a RARE block class (never-changing blocks are read every 10 minutes).
  - Trip summary v2 (wheel distance, trip distance with its method, odometer start/end, CVT temperatures, ratio range, TC
    slip steady/moving). Old trips' summaries are recalculated at app start ("Updating trip summaries… N of M" on Trips).
  - Fill-ups in the app: database v4 (additive table `fuel_up`), "Log fill-up" and "Fill-ups" on the Trips screen, odometer
    filled from the car automatically when a recent reading exists, real full-to-full economy ("Tank (real)").
    **Owner decision 2026-12-12:** this reverses the 2026-11-21 rule that fill-ups live only in the master spreadsheet.
  - Trip screen leads with a header card (Fuel (estimate), Tank (real), Distance, Odometer, CVT fluid, Avg
    speed, Warnings), then "All numbers". Live screen has a "Car" group; the typed entry is "Odometer (type it in)".
  - Exports: Health / Drive Context columns filled, a "Fuel-ups" sheet and `fuel_ups.csv`, README decoder table.
  - The owner dropped the "Send to Claude" export idea; it was not built.
- Older bullets above about "not released" or "the branch still has to be merged" are history: everything is on `main`.
- Roadmap: 1A trip recording → 1B hands-free start → 1C exports (single Excel workbook + full zip +
  README) and automatic backups with restore (**all built, v0.2.0**) → warnings, weather backfill, trip
  tags → Phase 2 Honda enhanced data (verified codes only) → Phase 3+ phone sensors →
  master-spreadsheet integration.

## Next
0. Done 2026-12-21: **v0.5.2 checked on the road.** Four drives (trips 35–38): no gaps, rpm in ~95 % of seconds,
   coolant/CVT every 1–2 s (never near the 10 s dash limit), no codes, no warnings; short ~12.2–12.5 V dips at low load
   (Honda charge control) stayed well under the 60 s battery rule. The owner says the Dashboard looks right. The app is
   **frozen**: no changes until the owner asks. Open findings for the next version, to settle with more data:
   - Distance: **settled 2026-12-24, see "First drive data from v0.5.3 and later".** The wheel-speed distance matches
     GPS on long highway trips; the odometer reads 2.6 % lower. Do not recalibrate. (The earlier note here said the
     wheels read ~2.4 % high against odometer and GPS on trips 27–34.)
   - The per-trip fuel estimate reads low against the pump: one tank of cold short trips was ~6.9 L/100 km estimated vs
     8.5 at the pump. The owner records fill-ups in their own ownership workbook (not the app's Fill-ups screen), so
     pump figures come from the owner, not from the export. Calibrate the estimate (and the distance) from those fills.
   - **Update 2026-12-21 (evening):** ideas (2) listen test and (5) module scan below are done; results are in the
     "v0.5.4" section at the top. (2) is closed (the bus is silent on the OBD port). (5) continues with the Full
     module scan of v0.5.4. Ideas (4) phone sensors and (6) crank voltage are built (v0.5.3) and
     confirmed in drive data on 2026-12-24 (see "First drive data from v0.5.3 and later").
   - **Owner's priorities for the next work (2026-12-21), nothing committed yet:**
     (a) accuracy: distance and fuel calibration above, then a CVT temperature warning with its limit set from trip data;
     (b) more Honda values, proven first: battery current, brake pressure, steering angle, yaw/lateral/longitudinal g;
     owner tests still wanted for A/C (warm day) and one full-throttle run (item 4);
     (c) trip helpers: offline plain-language DTC meanings with a "continue / stop soon / stop now" hint, a Share button
     on Backups, a low-storage warning, phone temperature and battery logging.
     The owner does **not** want in-app trends, charts, road-trip summaries or maintenance screens: they export often
     and have the data analysed outside the app. They asked whether a rewrite in another language would give more
     readings per second: no. The rate is set by the car's question-and-answer time over the adapter, not by the app.
     Options that could raise it: rebalance the poll tiers, and a listen-only test of the bus (`ATMA`, already
     allowed by the guard for diagnostics). Note that the export averages to one row per second.
     The owner said yes (2026-12-21) to all three for after the freeze: (1) rebalance the tiers (fast-changing values
     more often, slow ones less) and let the export keep more than one row per second; (2) a one-time listen-only test
     (`ATCSM1` then `ATMA`, about 30 s, parked with the engine running; sends nothing onto the bus) to see whether the
     car broadcasts its own frames on the OBD port. `ElmSession.monitor` exists, but Discovery only runs it when no ECU
     answers, so it has never run on this car. Do this test first: if the bus is busy, listening could replace much of
     the polling; if it is silent, drop the idea. (3) Look at the owner's driver-assist device logs, which may hold
     the car's own CAN frames at full rate (the owner would provide them; not part of this app).
     Also approved (2026-12-21), suggested order: (4) phone sensors as real phone readings: accelerometer/gyro (g-forces,
     and to prove the car's LIKELY yaw/lateral/longitudinal values), barometer altitude, phone temperature and battery;
     (5) a read-only service 22 scan (like the module 60 cluster scan) of modules never scanned: power steering,
     SRS, body control, climate, to find steering torque/motor current, light/wiper/defrost switches, A/C compressor;
     (6) battery health: lowest cranking voltage per start (first test whether the adapter is awake before the crank;
     today `adapter_voltage_before_start` is usually ~14 V, i.e. the engine was already running) and overnight drain;
     (7) owner tests to decode the unknown moving bytes (A/C on a warm day, one full-throttle run, lights / wipers /
     defrost one at a time while parked).
1. Done 2026-12-17: **v0.5.0 released** (PR #9 merged). GitHub billing was not fixed; the owner made the repository
   **public** instead (Actions are free on public repos), and CI and the release ran. Nothing personal is in the repo
   (exports and the workbook were never committed); the signing keystore is in the repo but protected by its secret
   password. The repository is public now: never commit personal details (location, travel plans, VIN, exports).
2. Done 2026-12-21: the owner decided the CVT temperature loses "unconfirmed" (no thermometer or scan tool will be used).
   Basis: overnight cold-soak agreement with coolant (1 °C vs 3 °C on a cold morning), slower warm-up than coolant,
   72–84 °C motorway plateau, same coding as the proven coolant/IAT bytes. The export README states this basis. There is
   still no CVT temperature alarm: set a limit from later trip data first.
3. Done 2026-11-25: the owner's exports (trips 1–18, events, scan) were analysed in a cloud session (data not kept).
   Odometer `22 7022` bytes 6–8 = km (`docs/superpowers/cluster-scan-findings.md`); Honda blocks in
   `docs/superpowers/honda-decode-findings.md`. The CONFIRMED values are now built (v0.5.0).
4. Owner tests still wanted: A/C on a warm day (no compressor flag found at −3 °C), a full-throttle / kick-down run for
   2320 b8-17. LIKELY values not yet built (steering angle, brake pressure, yaw/lateral, battery current/voltage) stay raw.

## Keeping chats small (context)
- One chat per job: one for decoding, a new one for building v0.5.0. Start each with "Read docs/HANDOFF.md and continue".
- Big analysis goes into scripts in the scratchpad that print short summaries, and findings go into docs, not chat.
- Building uses subagents (a fresh helper per task) so the main chat holds only results.
- Before a chat ends, update this file ("Last updated" line and "Next").

## Owner preferences
- Plain language; the owner is not a developer. Explain what to tap.
- Prefers "a fresh helper per step" (subagent-driven development) for building plans.
- Wants maximum real data; never fake or estimated readings presented as data.
- Gets files to/from the phone via a computer and USB (no GitHub login on the phone). Uploads zips
  and screenshots into the chat.

## Build and release
- Cloud environment **fit-logger** allows `dl.google.com`; its setup script installs the Android SDK
  at `/opt/android-sdk` and writes `local.properties`. Build: `./gradlew :obd-core:test
  :app:testDebugUnitTest :app:assembleDebug`.
- Signing: keystore `release/fitlogger-release.jks` (alias `fitlogger`); password is the GitHub
  Actions secret `RELEASE_KEYSTORE_PASSWORD` (owner also has it). Never regenerate the key.
- versionCode is derived from the version (`0.1.4` → 104, `0.2.0` → 200, `0.3.0` → 300, `0.4.0` → 400, `0.5.0` → 500). `APP_VERSION=x.y.z` or a
  `vX.Y.Z` tag sets it.
- **Releasing is automatic (since v0.4.0):** the version is in the `VERSION` file at the repository root. When a
  commit with a new version reaches `main`, `.github/workflows/release.yml` builds the signed APK (versionCode from that
  version) and publishes the GitHub release `vX.Y.Z` with `fit-logger-vX.Y.Z.apk` attached. If that version is already
  released, the run does nothing. A pushed `vX.Y.Z` tag or a manual run (workflow_dispatch) also works.
- **Owner's standing instruction (2026-11-24):** the owner does not want to do any GitHub steps. The assistant opens the
  pull request, waits for CI to pass, merges it into `main` itself, and watches the release run; the owner only
  installs the APK from the release page. Bump `VERSION` in every release PR (e.g. `0.5.1`).
- Gradle auto-installed **Build-Tools 35** into `/opt/android-sdk` during the v1 build. The
  environment setup script may want to preinstall it so a fresh session does not download it.
- Cloud sessions cannot push tags or delete remote branches (proxy refuses); that is why releases are triggered by
  merging to `main` instead.
- Stale remote branches `phase0-capture` and `fix/v0.1.1-diagnostics` can be deleted by the owner.

## Hard rules (from the spec)
- Read-only toward the car: trip logging uses only modes 01, 03, 06, 07, 09, 0A and 22 with exactly one 2-byte identifier from the committed Honda catalog (learning; the catalog now also includes module 60 identifier `7022`, request header `DA60F1`, reply `18DAF160`); the Honda scan also uses
  02, 19, 1A, 21, 22, 24. Adapter commands are an exact allowlist. The guard in `ElmSession` enforces it. Never clear codes.
- Store SI/native units; convert only for display/export.
- Every update must install over the old version (same key, higher versionCode, no destructive DB
  migrations).
