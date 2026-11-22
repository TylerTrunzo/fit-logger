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
- A clock that jumps backwards (negative time step) is not guarded in the distance and fuel totals.
- "Voltage before start" on a trip where the engine never started shows the last voltage seen; this is not yet documented.
- Wording: "1 gaps > 30 s" (plural for one).
- The waiting-time voltage kept for "voltage before start" has no age limit, so it can be hours old.
- Data-quality request counts cover only the last connection of a trip that reconnected, and are missing on interrupted trips.

## Trip service and notification (app)
- The notification can still say "Recording" for up to 3 minutes after a trip ends.
- No Pause button during the 30 s reconnect window.
- A trip paused or stopped during a reconnect gets the current time as its end, not the last reading.
- Stop is slow while Bluetooth is in the middle of connecting (the connect call blocks).
- A Start sent right after an idle disconnect, just before the service stops, can be dropped.
- If closing a trip left open by a crash fails, it can be recorded twice as "app restart" (cosmetic).
- The service releases its wake lock slightly before its last cleanup step finishes.
- An adapter that keeps dropping and coming back is retried without a limit.
- Closing a trip left open by a crash writes its "app restart" note and the close in two steps (not one transaction).

- An error inside the GPS listener (sink.gpsSamples on the GPS thread) is not caught and would crash the app.

## Hands-free start (app)
- When Android refuses to start the service from inside the service, the refusal is not recorded; a later success clears the last blocked note.
- The 4-hour pause expiry is only checked at the next trigger, and its event wording can be clearer.
- The idle callback can wait on a lock held during a database write (on the main thread).
- Not covered by tests yet: clearing on boot, probe rate limiting on the periodic check, saving and loading the auto-start state.

## Screens (app)
- "Delete all data" checks that logging is idle, but an auto-start in the same moment can race it.
- Some screens catch cancellation as an error and can show a stale error message.
- Status message colour is chosen by matching text; the delete confirmation could say more clearly what is kept.
- The "interrupted" flag on Trips is found by text matching instead of the stored close reason.
- Possible double padding at the screen edges on some phones (check on the device).
- The Trips list is not lazy; a very long list loads all at once.
- Live screen: buttons and odometer come before "All values"; the whole screen redraws every second; some keys (`_pct`, `_ratio`) show no unit.
- Back from Setup after "Fix" goes to Settings rather than where you came from.

## Excel and CSV export
- The Excel cell limit of 32,767 characters is not enforced (no field is near it today).
- A sheet named "History" (reserved by Excel) is not blocked; the app never makes one.
- A CSV line containing an Excel date value writes the object's text form.
- A leading tab is not treated as a formula start in the formula-injection guard.
- If reading data fails exactly at a sheet boundary, the export is not marked as failed.
- Health sheet: "; codes:" can start with a separator when the scan status is missing; the start-odometer window can run past the end of a trip shorter than 5 minutes.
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
- If storage keeps damaging the database, each fresh database is set aside again and the app restarts each time (a restart loop until the phone's storage is fixed); every damaged file is kept as `corrupt-*`.
- A damaged database is set aside only while its "database damaged" message is pending; if the app is killed before that message is saved, the next start could treat the missing file as an interrupted restore and put an old pre-restore copy back (the damaged data is kept as `corrupt-*`).
- A damaged live database counts as "opened fine" when rotating restore safety copies, so one safety generation can be lost (the data is kept as `corrupt-*`).
- Swap and rollback logic and some retention edge cases are not covered by tests.
