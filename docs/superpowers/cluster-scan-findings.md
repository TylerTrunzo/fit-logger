# Full cluster scan — findings (2026-11-25)

Scan by v0.4.0, module 60 (instrument cluster, request header `DA60F1`, replies from `18DAF160`), service 22 only,
all 65536 identifiers, finished. 23 positive, 2 locked (0x33: `7090`, `70F0`), the rest "not supported" (0x31).
The scan files themselves stay with the owner (not committed).

## Odometer: `22 7022` (CONFIRMED by the owner against the display, 2026-11-26)
Reply payload (after `62 70 22`), 54 bytes: `EC 00 00 00 00 00 02 1E E7 00 ...`.
Bytes 6–8 (0-based) as one 24-bit big-endian number: `0x021EE7` = **138,983**.
The owner's manual odometer entry on 2026-11-23 (first trip) was 138,856 km, and the scan read 7022 two days later,
so 138,983 = 127 km more. This fits an odometer in **km** (the US cluster shows miles, 138,983 km ≈ 86,360 mi).
Cross-check: trip 1 ended at 138,866 km (owner entry; the owner confirmed the display reads km), and the logged
distances of trips 2–16 (all before the scan) add up to 104.8 km, giving about 138,971 km; the cluster said 138,983,
only 12 km more (some driving was not logged). **Before use:** compare against the cluster display once (owner reads it in the same session), and check that the
value goes up with driving across two reads.

## Other positive replies (not decoded)
| DID | Length | Notes |
| --- | --- | --- |
| 7000 | 54 | ASCII `185T5A` (model code) |
| 7010, 7012, 7020, 7021 | 54 | start `FF FF FF FF FF FF`, look like bit fields (settings / options) |
| 7028, 7029, 702A | 54 | small 16-bit values (e.g. `00 9C 00 B1 00 67 00 E7 01 9B`); maybe gauges or fuel |
| 702B | 54 | mostly zero |
| 7068 | 54 | mixed bytes; unknown |
| 70A8 | 54 | `03 23 02 EB 02 E2` then `01 39 CB 64`; unknown (fuel economy / trip history?) |
| 70C0, 70C1, 70C2 | 54 | repeating `07 06` pairs; unknown |
| 70FE | 3 | `00 CB 38` = 52,024; unknown (a second distance counter?) |
| 70FF | 4 | `00` + ASCII `152` |
| E600 | 2 | `37 1F` |
| E602 | 3 | zeros |
| F100 | 4 | zeros |
| F110 | 17 | ASCII `78100T5AA420M1` (cluster part / software) |
| F112 | 31 | ASCII `K0115509` (serial) |
| F181 | 16 | ASCII `78109-T5A-A420` (part number) |

## For v0.5.0
Read `22 7022` from the cluster (header `DA60F1`) at the start and end of each trip and fill
`start_odometer_km` / `end_odometer_km` automatically (the manual entry stays as a fallback). That needs the
read-only guard to allow exactly this one request to module 60 in the trip profile. Only after the owner confirms
the value against the display.
