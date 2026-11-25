# Fit Logger — handoff (read this first in a new session)

Last updated 2026-11-25: **v0.4.1 is released** (GitHub release `v0.4.1`, `fit-logger-v0.4.1.apk`) and all work is merged
into `main`. The owner has v0.4.0 installed and is moving to v0.4.1. Next job: decode the owner's exports (see "Next").

## What this is
An Android app (Kotlin) for the owner's **2019 Honda Fit** that logs as much real OBD-II data as
possible through an **OBDLink MX+** (Bluetooth Classic) on a **Motorola Edge 70** (Wi-Fi only, no
cellular; travels with the owner on battery). Data is exported for AI analysis outside the app and
will later be merged with the owner's ChatGPT master spreadsheet (maintenance, fuel-ups, odometer)
into one dataset. No AI inside the app. iPhone is out of scope.

## Read next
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
- Older bullets above about "not released" or "the branch still has to be merged" are history: everything is on `main`.
- Roadmap: 1A trip recording → 1B hands-free start → 1C exports (single Excel workbook + full zip +
  README) and automatic backups with restore (**all built, v0.2.0**) → warnings, weather backfill, trip
  tags → Phase 2 Honda enhanced data (verified codes only) → Phase 3+ phone sensors →
  master-spreadsheet integration.

## Next
1. **Get the owner's data in.** The owner has a Full zip (over 30 MB, too big to upload in chat) and the Full cluster
   scan file in their Mac's Downloads folder. Ways in, easiest first:
   - In the app: Export → choose **Last 30 days** (or one month) → leave **Include database file** unchecked → Full
   zip. The database file is not needed (the CSVs hold everything). If still over 30 MB, export two months separately.
   - Or the owner shares one Mac folder through the Claude desktop app (Settings → Claude Code → Remote Control), then
   this session calls `list_computer_folders` / `request_computer_folder`. Downloads itself cannot be shared (as of
   2026-11-25 no folder was listed); a dedicated folder such as `~/FitLogger` works.
   Exports hold personal data (VIN, GPS): analyse them in the scratchpad, never commit them.
2. **Honda learning, decode:** from the per-trip CSVs (`did_` rows with raw hex, `learning_marker` events from the
   guided Learning test) match block bytes against known readings (RPM, speed, coolant, load, A/C, electrical loads,
   steering, brake, selector). Write findings to `docs/superpowers/honda-decode-findings.md` (no personal data). Only
   confirmed values become real readings (CVT temperature, CVT speeds, converter slip); never present a raw block as a value.
3. Cluster scan done: odometer candidate is `22 7022` on module 60 (see `docs/superpowers/cluster-scan-findings.md`); confirm it against the display before using it.
4. Then plan **v0.5.0**: the confirmed Honda values (Phase 2) plus fixes from `v1-known-issues.md`.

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
- versionCode is derived from the version (`0.1.4` → 104, `0.2.0` → 200, `0.3.0` → 300, `0.4.0` → 400). `APP_VERSION=x.y.z` or a
  `vX.Y.Z` tag sets it.
- **Releasing is automatic (since v0.4.0):** the version is in the `VERSION` file at the repository root. When a
  commit with a new version reaches `main`, `.github/workflows/release.yml` builds the signed APK (versionCode from that
  version) and publishes the GitHub release `vX.Y.Z` with `fit-logger-vX.Y.Z.apk` attached. If that version is already
  released, the run does nothing. A pushed `vX.Y.Z` tag or a manual run (workflow_dispatch) also works.
- **Owner's standing instruction (2026-11-24):** the owner does not want to do any GitHub steps. The assistant opens the
  pull request, waits for CI to pass, merges it into `main` itself, and watches the release run; the owner only
  installs the APK from the release page. Bump `VERSION` in every release PR (e.g. `0.5.0`).
- Gradle auto-installed **Build-Tools 35** into `/opt/android-sdk` during the v1 build. The
  environment setup script may want to preinstall it so a fresh session does not download it.
- Cloud sessions cannot push tags or delete remote branches (proxy refuses); that is why releases are triggered by
  merging to `main` instead.
- Stale remote branches `phase0-capture` and `fix/v0.1.1-diagnostics` can be deleted by the owner.

## Hard rules (from the spec)
- Read-only toward the car: trip logging uses only modes 01, 03, 06, 07, 09, 0A and 22 with exactly one 2-byte identifier from the committed Honda catalog (learning); the Honda scan also uses
  02, 19, 1A, 21, 22, 24. Adapter commands are an exact allowlist. The guard in `ElmSession` enforces it. Never clear codes.
- Store SI/native units; convert only for display/export.
- Every update must install over the old version (same key, higher versionCode, no destructive DB
  migrations).
