# Dashboard screen (v0.5.1) — short design

## Intent

The owner wants one screen to glance at while driving: is the car OK, what is this trip using, how much fuel is
left. It must be readable in a phone holder at arm's length, need no touching, and never show an estimate or an
unproven value as if it were a measurement.

## Goals

- New **Dashboard** tab, first in the tab row. The app opens on it once setup is done (a pending trip notification
  still opens Trips; setup not done still opens Setup).
- Dark background, very large text, nothing to tap or scroll on the dashboard itself, screen kept on while the tab
  is visible, usable in portrait and landscape.
- Content, top to bottom:
  1. **Status bar.** Green `CAR OK`, or red with one short reason (first that applies, in this order):
     - `CHECK ENGINE LIGHT ON` — latest `mil_on` = 1.
     - `TROUBLE CODE <code>` (first code; `+N more` when several) — `Recording.dtcs` not empty.
     - `ENGINE HOT <temp>` — `coolant_1` fresh and ≥ 108 °C.
     - `BATTERY NOT CHARGING <volts>` — `module_voltage` < 12.5 V continuously for ≥ 60 s while the engine runs
       (rpm fresh and > 500). Any fresh reading ≥ 12.5 V, a stale reading or the engine not running resets the timer.
     - CVT temperature never turns the bar red (unconfirmed reading).
  2. **Huge:** this trip's fuel estimate, labelled `L/100 km this trip (estimate)` (`mpg this trip (estimate)` with
     imperial). It is computed exactly as the trip card computes `economy_est_l_per_100km`, so the two agree when
     the trip ends. Shows `–` until the trip has 0.5 km (same rule as the summary).
  3. **Big:** fuel tank `%` (`fuel_level`), this trip's distance and time since the trip started.
  4. **Small row:** Coolant, Battery (module voltage), CVT `(unconfirmed)`.
- Imperial switch applies (mpg, mi, °F). Values are stored in SI as always; conversion is display-only.
- Stale values show `–`: older than 10 s for coolant, battery and CVT; older than 60 s for fuel level and the MIL
  (polled every 15 s).
- **Not recording** (no connection, waiting for the engine): a grey bar `Not connected` or `Waiting for engine`,
  and the last finished trip's distance, time and fuel estimate, labelled `Last trip`. With no finished trip yet:
  `No trips yet`.
- **After a reconnect inside the same trip** the totals continue if the app kept running. If the app was restarted
  mid-trip the totals restart and are labelled `since reconnect` instead of `this trip`, so they are never shown as
  the whole trip when they are not.

## Non-goals

- No new data is read from the car; no new channels, PIDs or Honda blocks. Read-only rules unchanged.
- No change to what is stored or exported, no database migration.
- No settings for the dashboard, no customisation, no charts.

## Anti-goals

- A dashboard failure must never stop or disturb logging.
- No red bar from a reading that is unconfirmed or stale.
- No number on the dashboard that disagrees with the trip card for the same trip.

## Approaches

1. **Live totals inside the recorder (chosen).** The recorder already sees every sample. It feeds them into the
   same accumulator `TripSummarizer` uses and publishes a small snapshot (distance, fuel litres, economy, complete
   flag) with each status update. Same arithmetic as the trip card by construction; cheap; no database reads.
2. **Re-summarise from the database every few seconds.** Exact too, but reads the whole trip each time — heavy on
   long drives and competes with logging for the database.
3. **Instant values only (no trip totals).** Simplest, but drops the owner's chosen headline number.

## Decisions

- The live snapshot reuses `TripSummarizer`'s private accumulator through a small public wrapper so live and final
  numbers share one code path. Taking a snapshot must not change the accumulator (wheel fill still pending is added
  to the snapshot without draining it).
- The live totals object lives with the trip service (one per process) and is kept while the recorder continues the
  same trip start time, so a Bluetooth reconnect does not reset it. A new trip start time starts new totals; totals
  started for a trip that had already begun before them are `complete = false`.
- Feeding the totals is wrapped so an exception there is caught and the dashboard simply shows `–`.

## Left to the builder

Exact font sizes and spacing within "status bar biggest-to-smallest: economy > tank/distance/time > small row";
how the last finished trip is looked up (the existing closed-trip list is fine).

## Addendum: keep looking after a lost link (also v0.5.1)

Today, when the Bluetooth link drops mid-trip and the 30 s reconnect fails, the trip closes as `link_lost` and the
auto-start policy treats it like any finished trip: a 60-minute quiet period during which the 15-minute periodic
check is ignored. While driving, no other trigger fires (already in the vehicle, already charging, car Bluetooth
already connected), so up to an hour can go unlogged without notice.

Change: a session that ended because the reconnect after a lost link failed (a trip was open) reports that to the
policy. The policy then sets no quiet period and asks for a normal probe (15 min, 20 s interval, with the usual fast
first phase), unless paused or a scan owns the adapter. While that follow-up search runs, the notification and the
Live screen say the adapter was lost and the app is looking again. Engine-off trip ends, user stops and pauses are
unchanged. If the car was switched off and the adapter went to sleep before the trip ended, the only cost is a
15-minute search.
