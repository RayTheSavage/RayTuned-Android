# RayTuned log format (version 1)

Each log is two files with the same name:

## `raytuned_YYYY-MM-DD_HH-mm-ss.csv`

```
Time (msec),Engine Speed (rpm),Calculated Load (%),Boost (psi),Manifold Absolute Pressure (kPa),...
0,2203,27.8,-6.7,55,...
48,2198,28.2,-6.6,55,...
```

- First column is milliseconds since the log started.
- Every other header is `Name (unit)`. This is the same style RomRaider uses, so the file
  opens directly in **Datazap, MegaLogViewer, Virtual Dyno, Excel/Google Sheets**.
- A blank cell means that value wasn't read in that sample.
- Decimal point is always `.`, whatever the phone's language.
- When a calculated value is logged (e.g. Boost), the raw inputs it came from
  (MAP, Baro) are always logged too, so it can be recalculated later.

## `raytuned_YYYY-MM-DD_HH-mm-ss.meta.json`

```json
{
  "format": "raytunes-log",
  "formatVersion": 1,
  "app": "RayTuned 0.1.0",
  "csvFile": "raytunes_2026-11-11_14-03-22.csv",
  "startedAt": "2026-11-11T19:03:22.120Z",
  "endedAt": "2026-11-11T19:05:10.004Z",
  "samples": 2140,
  "durationMs": 107884,
  "avgSampleRateHz": 19.84,
  "vehicle": { "vin": "JF1VA1...", "romId": "4A10C0D007", "ssmInit": "FF A2 10 ..." },
  "interface": "Tactrix OpenPort 2.0",
  "timeColumn": "Time (msec)",
  "columns": [
    { "id": "rpm", "name": "Engine Speed", "unit": "rpm", "header": "Engine Speed (rpm)",
      "decimals": 0, "source": "OBD2 PID 0x0C" }
  ]
}
```

### Why the metadata file matters for tuning
- **romId** ties the log to an exact calibration. A tune editor must only suggest
  changes to the ROM the log was recorded on.
- **columns[].id** is a stable key, so later tools can find "rpm" or "boost"
  even if the display name or unit changes.
- **source** records where each value came from (OBD-II PID, SSM address, or calculated),
  which matters when judging how trustworthy and how fast-updating a value is.

Future versions will only **add** fields; existing fields keep their meaning.
