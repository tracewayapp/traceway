# Span viewer E2E

Runs against disposable local services. The script sends two traces into the embedded demo's **Backend API** project (a checkout across four services with a failed payment, named after the run, and an AI agent) and changes the span viewer settings of `admin@localhost.com`, which it resets at the end. Do not point it at shared or production data.

1. Build `examples/devtesting-embedded` and run its binary in an empty temporary directory. Its Traceway backend listens on 8082 and seeds the test account and projects.
2. In `frontend`, build and run `npm run preview -- --host 127.0.0.1 --port 5180` (or `vite dev` with `TRACEWAY_API_PROXY` pointing at the backend).
3. Install the existing Playwright harness: `cd testing/shop/traffic && npm ci && npx playwright install chromium`.
4. From the repository root run `node testing/span-viewer/e2e.mjs ../spanviewer`.
5. Stop the dashboard and the embedded binary after testing.

`SPAN_VIEWER_BACKEND` and `SPAN_VIEWER_DASHBOARD` override the two URLs (defaults `http://localhost:8082` and `http://localhost:5180`). `PLAYWRIGHT_MODULE` and `CHROMIUM_PATH` point the script at another Playwright install or browser.

The runner checks, in a desktop browser: the tree with types, statuses, errors and service bands on a whole trace whose spans arrive without attributes, the details beside the chart with attributes fetched once per span, walking to a child and back, folding, every view setting, that nothing changes before **Apply**, that the settings are stored on the server and reach a second browser of the same user, a link to one span, the endpoint page and its link to the whole trace, and an AI trace. On an emulated phone (Pixel 7, touch): two-line rows without sideways scrolling, the details in a bottom sheet, the settings menu, both layouts. At tablet width: the details in a side sheet. It fails on any dashboard page error or console error and writes screenshots to the output directory.
