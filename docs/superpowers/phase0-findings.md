# Phase 0 findings (test drive, 2026-11-21)

Real-car results from the Phase 0 capture build (v0.1.4) on the owner's 2019 Honda Fit with an
OBDLink MX+ (firmware r3.1.3) and a Motorola Edge 70. These feed the Phase 1 plan.

## Protocol
- The car uses **ISO 15765-4 CAN, 29-bit IDs, 500 kbps** (ELM protocol 7). 11-bit requests get NO DATA,
  and the adapter's own auto-search fails if an 11-bit header was set beforehand.
- Functional requests go to `18DB33F1`; the engine ECU answers from **`18DAF10E`** (address `0x0E`),
  addressed physically with `ATSHDA0EF1`. Only this one ECU answers standard OBD requests.
- Mean response time about 45-66 ms. Multi-PID requests (up to 6 PIDs) work.

## Throughput (36-minute mixed drive)
- 44,358 Mode 01 requests, 99.9% answered (failures only at the start during protocol detection and
  after the engine was switched off).
- About 117 PID values per second; with all 40 PIDs in one round robin, each PID updated every 0.34 s.
- Request latency p50 45 ms, p90 52 ms, p99 82 ms.

## What the car supports
- Mode 01 (40): 01 03 04 06 07 0B 0C 0D 0E 11 13 15 1C 1F 21 23 24 2C 2D 2E 2F 30 31 32 33 3C 41 42 43 44
  47 49 4A 51 55 56 66 67 68 6C 9F. Note: no classic coolant PID 05; coolant comes from PID 67
  (sensor A/B). Intake air temperature likewise from PID 68.
- Mode 06 MIDs (12): 01 02 21 31 35 3A 3C 3D A2 A3 A4 A5.
- Mode 09 (6): 02 (VIN) 04 06 08 0A 14.
- No stored, pending or permanent DTCs; MIL off.

## Sanity checks
- RPM 697 (idle) to 4,102; top speed 79 mph; control module voltage 12.5-14.4 V;
  average LTFT about -3 %, STFT about -2 %.

## Lessons for Phase 1
- Discovery must try 29-bit CAN; keep the 11-bit path for other cars and the failure-only diagnostics
  (late-reply monitor, long timeout, ATD + auto-search, CAN monitor, ATCS, ATPPS).
- The once-per-trip `0101` can fail right at engine-off; end-of-trip reads must tolerate that.
- At engine-off the multi-PID fallback switched to single PIDs; trip-end detection should not be
  confused by that.
