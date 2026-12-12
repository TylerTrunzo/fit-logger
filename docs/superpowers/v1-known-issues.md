# v1 (v0.2.0) known issues

Small issues found in the reviews of the v1 build that were judged safe to ship. None loses data or
stores a fake reading. Grouped by area, one line each. Fix them when they turn up in real use or when
the area is next touched. Developer-only test gaps are listed briefly here; the full list is in the
build notes (the v1 build ledger).

## Polling the car (obd-core)
- One failed multi-PID request for an ECU is cleared by any later success; a flaky ECU may keep retrying multi-PID requests instead of settling on single requests.
- Samples are flushed only after a whole ECU poll, so in single-PID fallback a batch can sit in memory longer than the intended 500 ms.
- The reply to `ATSH` (set header) is not checked before the app assumes the header changed.
- The "engine off" timer uses the newest RPM from any ECU rather than only the engine ECU.
- `TripRecorder.kt` is long (about 460 lines); splitting the once-per-trip reads from Mode 01 polling would make it easier to change.
- Not covered by tests yet: the no-response trip end, fallback without no-response, `ATSH` on an ECU change, idle disconnect with a trip open, short replies.
- A PID whose learned length is 0 is polled singly; a bare `41 PP` reply learns length 0 (works, but untidy).
- Diagnostic code text is formatted with the phone's locale instead of a fixed one.

## Trip summary (obd-core)
- Two readings with the same timestamp: the summary only sees the ones already processed at that moment.
- ~~A clock that jumps backwards (negative time step) is not guarded in the distance and fuel totals.~~ Fixed in v0.5.0.
- "Voltage before start" on a trip where the engine never started shows the last voltage seen; this is not yet documented.
- ~~Wording: "1 gaps > 30 s" (plural for one).~~ Fixed in v0.5.0.
- The waiting-time voltage kept for "voltage before start" has no age limit, so it can be hours old.
- Data-quality request counts cover only the last connection of a trip that reconnected, and are missing on interrupted trips.

## Trip service and notification (app)
- Fixed in v0.3.0: the adapter no longer stays awake because of the 15-minute check (quiet hour and back-off), and switching off is recorded as `engine_off`.
- The notification can still say "Recording" for up to 3 minutes after a trip ends.
- No Pause button during the 30 s reconnect window.
- A trip paused or stopped during a reconnect gets the current time as its end, not the last reading.
- Stop is slow while Bluetooth is in the middle of connecting (the connect call blocks).
- A Start sent right after an idle disconnect, just before the service stops, can be dropped.
- If closing a trip left open by a crash fails, it can be recorded twice as "app restart" (cosmetic).
- The service releases its wake lock slightly before its last cleanup step finishes.
- An adapter that keeps dropping and coming back is retried without a limit.
- Closing a trip left open by a crash writes its "app restart" note and the close in two steps (not one transaction).

- ~~An error inside the GPS listener (sink.gpsSamples on the GPS thread) is not caught and would crash the app.~~ Fixed in v0.3.0 (logged as a `gps_error` event).

## Hands-free start (app)
- When Android refuses to start the service from inside the service, the refusal is not recorded; a later success clears the last blocked note.
- The 4-hour pause expiry is only checked at the next trigger, and its event wording can be clearer.
- The idle callback can wait on a lock held during a database write (on the main thread).
- Not covered by tests yet: clearing on boot, probe rate limiting on the periodic check, saving and loading the auto-start state.

## Screens (app)
- "Delete all data" checks that logging is idle, but an auto-start in the same moment can race it.
- Some screens catch cancellation as an error and can show a stale error message.
- Status message colour is chosen by matching text; the delete confirmation could say more clearly what is kept.
- ~~The "interrupted" flag on Trips is found by text matching instead of the stored close reason.~~ Fixed in v0.5.0.
- Possible double padding at the screen edges on some phones (check on the device).
- The Trips list is not lazy; a very long list loads all at once.
- Live screen: buttons and odometer come before "All values"; the whole screen redraws every second.
- ~~Live screen: some keys (`_pct`, `_ratio`) show no unit.~~ Struck in v0.5.0: `_pct` is handled in Units; `cvt_ratio` is shown with 2 decimals in the Car group; the general display helper still has no `_ratio` rule (no live reading uses it today).
- Back from Setup after "Fix" goes to Settings rather than where you came from.

## Excel and CSV export
- The Excel cell limit of 32,767 characters is not enforced (no field is near it today).
- A sheet named "History" (reserved by Excel) is not blocked; the app never makes one.
- A CSV line containing an Excel date value writes the object's text form.
- A leading tab is not treated as a formula start in the formula-injection guard.
- If reading data fails exactly at a sheet boundary, the export is not marked as failed.
- Health sheet: "; codes:" can start with a separator when the scan status is missing.
- ~~Health sheet: the start-odometer window can run past the end of a trip shorter than 5 minutes.~~ Fixed in v0.5.0.
- The list of non-PID channel keys is kept in two places.
- Tapping Excel before the size estimate is ready skips the per-month offer; the partial per-month export message can be clearer.
- Not covered by tests yet: local time in "All Readings", events between trips.

## Backups and restore
- No automatic rollback if Room fails to open a restored database after the restart (the restore is checked to open before the swap, so this is unlikely).
- The idle check and the database swap are not one atomic step.
- A backup manifest without `formatVersion` is accepted.
- Backup retention counts months in UTC rather than local time.
- The first start after a restore may do recovery file moves on the main thread.
- The recovery message after a put-back can name the wrong data in rare cases; files named `.unopenable-*` are not mentioned to the owner.
- Fixed in v0.3.0: a damaged file that cannot be moved aside no longer stops logging silently (the owner is told, the file stays), and no thread can reopen a fresh empty database after damage is found.
- If storage keeps damaging the database, each fresh database is set aside again and the app restarts each time (a restart loop until the phone's storage is fixed); every damaged file is kept as `corrupt-*`.
- ~~A damaged database is set aside only while its "database damaged" message is pending; if the app is killed before that message is saved, the next start could treat the missing file as an interrupted restore and put an old pre-restore copy back (the damaged data is kept as `corrupt-*`).~~ Fixed in v0.3.0 (the message is saved before the file is moved).
- A damaged live database counts as "opened fine" when rotating restore safety copies, so one safety generation can be lost (the data is kept as `corrupt-*`).
- Swap and rollback logic and some retention edge cases are not covered by tests.

## v0.3.0 (small issues left, none loses data or stores a fake reading)

- ~~A short, quiet start-up: a Stop tapped just as a trip starts could end the trip as "stopped".~~ Fixed in v0.4.0.
- Warnings and alerts: no tests at the exact limits (fuel trim 10.0, 13.5 V, 300 s); the live-alert hold times assume an update about once a second; the check-engine light is compared to exactly 1.
- Warnings history picks the "previous trip" by trip number rather than start time.
- Weather: the error log says "will retry" for answers that will not be retried; an invalid number can show as 0.0.
- Trip notes: ~~the note is saved a moment after typing, so killing the app within one second loses the last words~~ (fixed in v0.4.0: saved when the app goes to the background); a "not found" notice can linger.
- Trip README: wording says "previous trip" and "three trips" in fixed text; the Units row leaves out the US-gallon exception; the adapter address is written in the scan README.
- Honda scan: the 30-second re-check can take up to about 55 s; a scan Start tapped just as one finishes can be ignored; Mode 19 failure type 00 gets no second pass; ~~some commands are not checked for a matching echo~~ (fixed in v0.4.0 for Modes 19 and 1A); the file reads the database in two passes, so a scan still running can show slightly different numbers.
- Damaged-database recovery: a file that was only partly moved is reported as left in place; the "left in place" message can show once more after a restore; a failed flag-clear could set aside a healthy database (rare); a few extra app restarts are possible in odd cases.
- Not covered by tests yet: the new Settings, scan and notification screens on a real phone; starting, stopping and restoring wiring in the service and activity; the first run of the version 1 to 2 database upgrade on a phone (the owner checklist covers it).
- Fixed in v0.4.0: a scan refused after it stopped trip logging now starts looking for the car again; the scan file now fills in the VIN from the engine's stored answer.

## v0.4.0 (small issues left, none loses data or stores a fake reading)

- Honda learning: when standard rounds take 650 to 750 ms, learning can stall for a round; with two modules the "reserved first" comment overstates what is guaranteed; a block batch of 5 to 7 slots reserves only one slot for unfinished blocks.
- Honda learning: block classes (moving / steady) are not saved when the link is lost, and the `honda_learning` event is not written again on a trip that continues after a reconnect.
- Honda learning: the saved block classes are written with a hand-made text format (checked, but a standard library would be cleaner); one constant for the null-reply back-off is unused.
- Starting: a trigger that extends a window already running does not give it a fresh fast phase; the remembered socket method is not tied to the adapter's address; the short failure reason is a guess from Android's error text; the retry loop has no test.
- Pause: for a moment after pausing the Pause button can still show; during the 30 s reconnect after a lost link the screen can still show Pause while it is trying again.
- Learning test: if you stop at the "Is the selector in P?" question the step gets an end marker without a start; a test left waiting at that question never ends by itself until the app closes; a test is lost if Android kills the app.
- Car Bluetooth guard: the automatic clear of a matching address has no test; the new screens are only checked by building, not by tests (the owner checklist covers them).
- Cluster scan: the 3-hour wake-lock limit is shorter than a very slow run (it can be resumed); the number 65536 is written into the scan README by hand; one hint wording could be clearer.
- Not covered by tests yet: the first run of the version 2 to 3 database upgrade on a phone, restoring a version 2 backup, the service wiring for the guided test and the scan screens (the owner checklist covers them).
