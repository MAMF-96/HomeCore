# Energy and statistics

Server only. Requires the recorder (default on, `HOMECORE_RECORDER_KEEP_DAYS` 10 days).

| Feature | Where | Notes |
|---|---|---|
| History | History graph cards, `GET /api/history/period` | At most 31 days, 100 entities, 50,000 rows per query |
| Logbook | System, Logbook | |
| Statistics | `statistics-graph` card | 5-minute and hourly rows. 5-minute rows are purged with states; hourly rows stay |
| Energy | System, Energy and the `energy-summary` card | Energy preferences (sources, tariffs) with costs. Admins save preferences |
| Utility meters | Helpers, utility meter | Cycles, net consumption, reset and calibrate |

Set up: open System, Energy, choose your energy and power sensors and tariff, save. Use Helpers to add `utility_meter`, `derivative` and `min_max` sensors if your devices report only power.

Not all hardware reports compatible energy sensors; the feature was verified with fixtures only.
