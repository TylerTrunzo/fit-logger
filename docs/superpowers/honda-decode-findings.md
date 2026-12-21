# Honda block decode findings (v0.4.0 learning data)

Analysis of the raw Mode 22 blocks recorded with Honda learning on (trips 10-18, 2026-11-24 to 2026-11-25,
about 90,000 block reads) and the guided parked Learning test (trip 11, 35 marked steps). Analysis only: no app
code was changed. Scripts lived in a scratch folder and are not part of the repo.

## How to read this

- **Byte numbering:** byte 0 is the first data byte after the `62 XX XX` reply header, i.e. the first byte of the
  `raw` hex in the per-trip CSV. `b9-10` means the 16-bit big-endian value `256*b9 + b10`.
- **Module:** `0E` = engine/CVT computer (answers `18DAF10E`), `28` = VSA (answers `18DAF128`).
- **Evidence:** "r" is the Pearson correlation of the block field against a standard reading interpolated to the
  block's timestamp, pooled over trips 10-18 (n = number of block reads). Blocks are read every 2-5 s, so fast
  signals (rpm, speed) lose a little correlation to timing alone.
- **Confidence:** CONFIRMED = r > 0.98 with a plausible scale, or exact flips across repeated steps/trips.
  LIKELY = consistent physics and behaviour but no direct reference. UNKNOWN = moves, meaning not pinned down.
- 41 of the 106 catalog blocks never changed a byte in any trip (identification-like or unused); they are listed at
  the end.

## CVT (engine module 0E)

The engine computer runs the CVT. Blocks **2301** and **2322** hold the CVT speeds; **2321** holds the selector.

| DID | Bytes | Formula | Unit | Meaning | Confidence |
|---|---|---|---|---|---|
| 2301 | b26 | `b26 - 40` | °C | **CVT fluid temperature** | ACCEPTED by owner 2026-12-21 (cold-soak match with coolant; no thermometer check) |
| 2301 | b25 | raw | - | CVT fluid temperature sensor raw (falls as it warms) | LIKELY |
| 2301 | b7-8 | `b7-8` | rpm | Engine speed | CONFIRMED (r 0.999 vs PID 0C, slope 0.995) |
| 2301 | b9-10 | `b9-10` | rpm | **Drive (input) pulley speed** | CONFIRMED |
| 2301 | b11-12 | `b11-12` | rpm | **Driven (output) pulley speed** | CONFIRMED |
| 2301 | b4 | `b4` | km/h | Vehicle speed | CONFIRMED (r 1.000) |
| 2322 | b13-14 | `b13-14` | rpm | **Input shaft (turbine) speed** | CONFIRMED |
| 2322 | b9-10 | `b9-10` | rpm | Driven pulley speed (same signal as 2301 b11-12) | CONFIRMED |
| 2322 | b15-16 | `b15-16` | rpm | Second output-side speed, 0.995 × driven (output shaft?) | LIKELY |
| 2322 | b28 | `b28 / 64` | ratio | **Actual pulley ratio** | CONFIRMED (r 0.9999) |
| 2322 | b26 | `b26` | % | **Torque converter speed ratio** (input shaft / engine × 100) | CONFIRMED (r 0.999, slope 1.00) |
| 2322 | b32 | flags | - | Lock-up state: 0x00 stopped, 0x11 moving, 0x19 = fully locked | LIKELY |
| 2322 | b23 | flags | - | bit4 clear in D, bit6 set in L, bit3 at high rpm | LIKELY (bit6 = L) |
| 2322 | b4, b6, b7, b8, b21, b22 | `bN` | km/h | Six copies of vehicle speed (within ±1 km/h) | CONFIRMED |
| 2322 | b30-31 (s16) | `x × 0.0008` | m/s² | Vehicle acceleration estimate | LIKELY (r 0.94 vs d(speed)/dt) |
| 2322 | b34-35 (s16) | `x × 0.00063` | m/s² | Filtered acceleration (or target) | LIKELY (r 0.90) |

**Derived values (no new reads needed):**

- **CVT ratio** = `2301 b9-10 / 2301 b11-12` (both in one reply). Moving range seen: 0.411 to 2.59, median 0.63;
  matches the Fit CVT's published 2.526 to 0.408 span. `2322 b28 / 64` gives the same within 0.01.
- **Torque-converter slip** = `2301 b7-8 − 2301 b9-10` (engine minus drive pulley, one reply, valid in D/L while
  the wheels turn). Above 60 km/h: median 2 rpm, 10-90 % range −4 to +9 rpm (locked up). Pulling away: up to
  ~550 rpm. At a standstill in gear the drive pulley reads 0, so slip = engine rpm (stall).
  In P/N use `PID 0C rpm − 2322 b13-14` instead (input shaft spins, pulleys stopped).
- **Driven pulley speed per km/h:** 49.2 rpm per km/h of PID 0D speed (1-99 % range 48.7-53.4), so the
  output side tracks road speed.

**Evidence for the speeds.** In P and N (trip 11 gear steps) 2322 b13-14 reads about engine rpm
(2*256+175 = 687 rpm at 696 rpm) while 2301 b9-10 and b11-12 read 0; in R, D and L with the brake on all three
read 0. That is exactly the input shaft (spins with the converter turbine whenever no clutch holds it) versus the
two pulleys (tied to the wheels through the belt). While moving in D, input shaft ≈ drive pulley, and
drive/driven sweeps 2.5 → 0.41 as the car speeds up (e.g. 1081/432 rpm = 2.50 at 8 km/h, 2302/5303 = 0.43
at 109 km/h, trip 10).

**Evidence for CVT fluid temperature (2301 b26).** It sits in the block's temperature group next to coolant
(b19 raw / b20 = coolant + 40, r 1.000) and intake air (b29 raw / b30 = IAT + 40, r 1.000), with the same
"raw sensor byte falls, value byte rises" pattern from a third thermistor whose raw-to-temperature curve differs
from the coolant one. Behaviour matches CVT fluid, not any standard reading:

| Trip | Gap before | Start / 10 min / 30 min / end (°C) | Coolant start / end |
|---|---|---|---|
| 10 (cold, −7 °C outside) | overnight | 1 / 23 / 50 / 53 | 3 / 81 |
| 16 (cold) | 16 h | 3 / 20 / 34 (end, 24 min) | 13 / 80 |
| 15 | 3.5 h | 21 / 39 / 56 | 32 / 83 |
| 11 (parked test) | 34 min | 42 → 55 at idle | 56 / 84 |
| 18 | 51 min | 61 → 71 | 85 / 83 |

It starts near ambient after a night, warms much slower than coolant, keeps rising after coolant has levelled at
~80 °C, cools slowly between trips, and never jumps. Not yet checked against a reference (HDS or a thermometer
on the pan), so LIKELY rather than CONFIRMED.

## Selector position and brake

| DID | Bytes | Values | Meaning | Confidence |
|---|---|---|---|---|
| 2321 (0E) | b5 (b13 is a copy) | P 0x80, R 0x40, N 0x20, D 0x10, L 0x08 | **Selector position** (one bit per position) | CONFIRMED |
| 4004 (28) | b46 | P 0, R 1, N 2, D 3, L 4 | Selector position as seen by VSA | CONFIRMED |
| 2321 (0E) | b9 | 0x80 D/L, 0x40 R, 0 P/N | Drive range engaged (forward / reverse) | CONFIRMED |
| 2661 (0E) | b7 bit4 | set in P/N | Park/neutral | CONFIRMED |
| 2661 (0E) | b13 bit0 | set only in R | Reverse | LIKELY (one step) |
| 2322, 23E0, 2612 | 2322 b26, 23E0 b20, 2612 b47 | 0x60 in P/N, 0 in gear | P/N (2322 b26 is really the converter ratio) | CONFIRMED |
| 3004 (0E) | b29 bit0 | 1 = pressed | **Brake switch** (engine computer) | CONFIRMED |
| 4001 (28) | b13 bit1 | 1 = pressed | Brake switch (VSA); 4004 b15 bit0 is a copy | CONFIRMED |
| 2321 (0E) | b25 bit6 | 1 = pressed | Brake switch (slow block) | LIKELY |
| 4005 (28) | b8 (b29, b31 copies) | 25 released, 115-127 pressed | **Brake fluid pressure**, raw | LIKELY (scale unknown) |
| 2320 (0E) | b7 bit7 | set only in P with brake pressed | Shift-lock release | LIKELY |

Evidence: 2321 b5 reads 0x80/0x40/0x20/0x08 in the gear_p/r/n/l steps and 0x10 in every one of 369 reads
above 15 km/h on trips 10-18 (2321 was not read during the 16 s gear_d step). 4004 b46 steps 0-1-2-3-4 through
the same steps and reads 3 in all 1,021 moving reads. 3004 b29 and 4001 b13 follow each press and release of the
three brake steps within one read and stay set through the "foot on the brake" gear steps; 4005 b8 rises from 25 to
~120 at the same moments and correlates −0.61 with acceleration while driving.

## Steering, yaw and acceleration (VSA module 28)

| DID | Bytes | Formula | Unit | Meaning | Confidence |
|---|---|---|---|---|---|
| 4001 | b20-21 (4005 b18-19 copy) | `b20-21 − 1126` | ≈ degrees, + = right | **Steering wheel angle** | LIKELY |
| 4005 | b11 | `b11 − 125` | ≈ deg/s | **Yaw rate** | LIKELY (r 0.96 vs GPS heading rate, slope 0.95) |
| 4005 | b14 | `(b14 − 125) × 0.17` | m/s² | Lateral acceleration | LIKELY (r 0.87) |
| 4005 | b23 | `(b23 − 125) × 0.15` | m/s² | Longitudinal acceleration | LIKELY (r 0.88) |
| 4004 | b8, b9, b10, b11 | `bN × 1.60` (likely mph) | km/h | **Four wheel speeds** (order not known) | CONFIRMED (r 1.000) |
| 4004 | b40 | `≈ 47.7 × b40` | rpm | Engine speed copy | CONFIRMED (r 0.998) |

Steering evidence: parked, the value sits at 1118-1125 with the wheel straight; during steer_right it climbed
672 → 860 → 1516 → 1588 (left lock to right lock) and settled at 1125 after steer_center (no VSA read landed in
steer_left). While driving it tracks yaw rate / speed (r 0.967, better than yaw alone, 0.88), which is how a
steering angle behaves. With the Fit's wheelbase and a typical ~15:1 ratio the fit gives about 0.9-1° per unit,
and ±460 units lock to lock is about 2.6 turns. Scale still needs a check.

Wheel-speed scale: GPS speed / raw = 1.596-1.604 for the four bytes (973 moving reads), so the raw unit is about
1 mph. PID 0D vehicle speed reads 3.9 % below GPS on this car, so do not calibrate against PID 0D.

## Electrical

| DID | Bytes | Formula | Unit | Meaning | Confidence |
|---|---|---|---|---|---|
| 2661 (0E) | b51 | raw | - | **Electrical load** (ELD-type reading) | CONFIRMED as load; scale UNKNOWN |
| 2681 (0E) | b8-9 (signed) | `x / 100` | A, + = charging | **Battery current** | LIKELY |
| 2681 (0E) | b6-7 | `x / 1000` | V | Battery voltage | LIKELY (level 0.07 V above PID 42) |
| E600 (0E) | b0-1 | `x / 1000` | V | Supply or charging-target voltage | LIKELY (median within 0.01 V of PID 42) |

2661 b51 in trip 11, median per step: baseline 24, A/C + blower 43, fan 1/2/3/4 = 33/39/49/56, fan off 24, low
beams 63, lights off 24, rear defrost 52, defrost off 24, all loads 128, all off 24. Every change lands within one
read (~3 s) of the marker. Steering and brake steps leave it at 24.

2681 b8-9 behaves like a battery current sensor: +19.2 A just after the −7 °C cold start (trip 10) tapering to
~1 A over 30 min; +6.9 A tapering to ~2.6 A on trip 16; short dips (down to −4 A) each time a big load
switches on (low beams, defrost, steering to lock) before the alternator catches up. 2681 b10-11, b18 and b22
change slowly between or within trips (battery temperature / state of charge?) and are UNKNOWN.

## Values that mirror standard readings (engine module 0E)

Useful only as cross-checks; the standard PIDs already give them.

| DID | Bytes | Formula | Matches | r |
|---|---|---|---|---|
| 2610 | b6 / E602 b0-1 | `b6 × 64` / `b0-1 / 4` | rpm | 0.999 |
| 2610 | b8, b9 | `b8 / 2.58` | throttle % | 0.996 |
| 2610 | b10 raw, b11 | `b11 − 40` | coolant 1 °C | 1.000 |
| 2610 | b12 raw, b13 | `b13 − 40` | intake air °C | 1.000 |
| 2610 | b14 raw, b15 | `b15` | MAP kPa | 0.998 |
| 2610 | b17 / b18 | `b17` / `b18` | baro kPa / speed km/h | 0.996 / 1.000 |
| 2610 | b19, b40 | `bN / 2.55` | engine load / absolute load % | 0.986 / 0.981 |
| 2610 | b21; b50-51 (s16) | `b21/2 − 64`; `x / 10` | timing advance ° | 0.990 |
| 2610 | b34-35 (2660 b38-39) | `x / 100` | MAF g/s | 0.994 |
| 2610 | b37 raw, b38 | `b38 − 40` | coolant 2 °C | 1.000 |
| 2611 | b10 / b11 | `(x − 128) × 100/128` | STFT / LTFT % | 0.95 / 1.000 |
| 2612 | b6, b7 / b10, b11 | as PID scale | pedal / throttle % | 0.995 |
| 2613 | b6 | `b6 / 2.55` | evap purge % | 0.989 |
| 2662 | b12-13 | `x / 10 − 40` | catalyst temp °C | 1.000 |
| 268E | b8-9 | `x × 10` | fuel rail pressure kPa | 0.978 |
| 2693 | b6 raw, b7 | `b7 − 40` | intake air 2 °C | 1.000 |
| 2660 b46-47, 2665 b8-9 | | `x` | run time s | 1.000 |
| 2340 b13, 2660 b20, E411 b7 | | low byte, +1 per km | distance since codes cleared | 1.000 |
| 3004 | b6, b10-11, b24, b27 | | speed, MAP, rpm/40, throttle | 0.997+ |

## Moving bytes still unknown

- **2320** b8-11 (two pairs, fall with load), b14-15 (pair, r 0.93 with engine load, higher in R/D/L than P/N),
  b16-17 (pair, high when cold, rise with speed). Paired, CVT-only, and not in the standard set: good candidates
  for pulley/line pressure or solenoid commands. Need a CVT-specific test.
- **2322** b17-19: moves with the brake in P/N and with ratio while driving (r 0.68); b24-25, b27 small signed
  values (ratio change rate?); b29 a slow per-trip counter.
- **2610** b25 and **266C** b17: rise with every idle load (A/C, lights, defrost, gear engaged) and drop when
  revving: idle air / torque correction. 2693 b22-33: torque-like signed values that change with gear.
- **2685** b6-9 (four similar bytes; rise in R/D), 2681 b7, 2683/2684 (slow counters), 2613 b6 (started rising
  at the A/C step and kept rising), 266D, 2678 b7 (climbs steadily while parked).
- No **A/C compressor** flag was found. At −3 °C outside the compressor most likely never engaged; the A/C step
  only shows the blower load in 2661 b51.
- No **headlight**, **defrost** or **fan speed** switch flag was found; they show only through 2661 b51.

## Blocks that never changed (trips 10-18)

Engine: 2300 2311 2330 2331 2332 2333 2341 2342 23E1 23E2 23E3 23E4 2600 2601 2615 2620 2621 2622 2623 2625 2630
2676 267E 267F 2688 3000 3001 3008 300C E5FF. VSA: 4000 4002 4003 4006 4030-4032 4034-4039. Barely changing
(a few values over 9 trips): 2321 (selector, brake), 2323, 2340, 23E0, 266A, 266F, 2673, 2679, 2686, E41x, E50x,
4007, 4008, 4033, 4070-4073. These could drop to the 30 s "steady" rate, or out of the fast set.

## For v0.5.0

Worth adding as real decoded readings (polling notes in brackets):

1. **CVT fluid temperature** = 2301 b26 − 40 °C. Fills the workbook's CVT min/avg/max/end C columns. [2301 at
   least every few seconds; it changes slowly.]
2. **CVT ratio** = 2301 b9-10 / b11-12 (or 2322 b28 / 64).
3. **Drive pulley, driven pulley and input shaft speeds** (2301 b9-10, 2301 b11-12, 2322 b13-14), rpm.
4. **Torque-converter slip** = 2301 b7-8 − b9-10 (in D, moving) and **converter speed ratio** 2322 b26 %.
   Fills the Steady/Moving TC gap columns. [2301 and 2322 as fast as the budget allows, ideally ~1 s.]
5. **Selector position** from 2321 b5 (P/R/N/D/L), with VSA 4004 b46 as a cross-check.
6. **Brake switch** from 3004 b29 bit0 (engine) or 4001 b13 bit1 (VSA).
7. **Wheel speeds** 4004 b8-11 (× 1.60 km/h) and **yaw rate** 4005 b11.
8. **Battery current and voltage** 2681 b8-9 / 100 A, b6-7 / 1000 V, and **electrical load** 2661 b51 (raw).
9. Steering angle (4001 b20-21 − 1126), lateral and longitudinal acceleration (4005 b14, b23) once their scales
   are checked.

Still needs a dedicated test:

- **CVT temperature reference:** one reading from a scan tool (HDS or similar that shows ATF/CVT temp), or a
  thermometer on the transmission pan after a long drive. A hot-day drive would also show the top of the range.
- **A/C on a warm day** (above ~15 °C) so the compressor actually runs; repeat A/C on/off three times.
- **Selector D** in the parked test (2321 is read slowly; hold each position ≥ 20 s) and **S mode** if the car
  has it; repeat P-R-N-D-L twice.
- **Steering scale:** note the wheel at straight, a quarter turn and half turn each way, and count lock-to-lock
  turns; hold each position 10 s so VSA blocks land in every step.
- **Brake pressure scale:** light, medium, hard pedal holds of 10 s each.
- **Electrical load and battery current scale:** a clamp meter on the battery lead during the load steps.
- **Lock-up flags:** a steady 60-80 km/h cruise with gentle throttle changes, logged with 2322 at ~1 s.
- **2320 pairs:** a full-throttle pull and a kick-down from cruise (CVT pressures should spike).

## Trips 19 and 20 (decoded 2026-12-12)

Two more ~108 km drives with learning on, no special tests. Everything above held: CVT fluid temperature 9 → 78 °C and
5 → 84 °C (levels at 72–78 °C), 2301 engine rpm r 0.9997 vs PID 0C, ratio 0.41–2.8 while moving (up to 4.1 only below
6 km/h, so use the ratio only when the driven pulley turns ≥ 300 rpm), converter gap at cruise median 3–4 rpm, wheel
speed GPS ÷ raw 1.594 / 1.596, VSA selector P/R/N/D as expected. Block reads ran at about 8.4 a second (2301/2322 every
~5.7 s, 4004 every ~6.5 s with 30 s holes after a missed VSA read). Details: `specs/2026-12-12-v050-design.md`.
