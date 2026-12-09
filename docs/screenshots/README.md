# Screenshots for the Project Report

Capture these images while the system is running with all three backends healthy.
Use a browser window at least 1280 px wide so the dashboard layout is fully visible.
Save the files in this folder with the names below, then insert them at the matching
placeholders in `docs/project-report.md`.

| File | What to capture | Suggested moment |
|---|---|---|
| `01-dashboard.png` | Full dashboard: KPI cards, backend cards, traffic chart, latency chart | After startup, before traffic |
| `02-backends.png` | Backend cards/table showing `HEALTHY`, active/total connections, RTT | After a load test |
| `03-round-robin.png` | Traffic distribution after an even Round Robin run | After 90 Round Robin connections |
| `04-least-connections.png` | Active connection counts with held connections | While connections are held open |
| `05-adaptive.png` | Latency chart and distribution showing the slow backend avoided | During/after the Adaptive test |
| `06-failure.png` | Backend-B `UNHEALTHY`, `BACKEND_FAILED` event, backend-failure KPI | After stopping Backend-B |
| `07-recovery.png` | Backend-B `HEALTHY` again and `BACKEND_RECOVERED` event | After restarting Backend-B |
| `08-load-test.png` | Console output of `scripts\test-load.bat` with 0 failures | After a load test |
| `09-status.png` | Console output of `scripts\status.bat` | Before the demo |
| `10-shutdown.png` | Console output of `scripts\stop-netroute.bat` and free ports | At the end |

Do not edit the screenshots to change values. The numbers must match the live system
and the values recorded in `docs/testing.md`.
