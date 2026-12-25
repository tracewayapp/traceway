# Filter bar E2E

Runs against disposable local services. The script sends logs and requests of three services, all named after the run, into one project, creates one paused monitor there, and saves one personal filter per device. Do not point it at shared or production data.

1. Build `examples/devtesting-embedded` and run its binary in an empty temporary directory. Its Traceway backend listens on 8082 and seeds the test account and projects.
2. In `frontend`, build and run `npm run preview -- --host 127.0.0.1 --port 5180` with `TRACEWAY_API_PROXY=http://127.0.0.1:8082`.
3. Install the existing Playwright harness: `cd testing/shop/traffic && npm ci && npx playwright install chromium`.
4. From the repository root run `node testing/filter-bar/e2e.mjs ../filter-bar`.
5. Stop the dashboard and the embedded binary after testing.

`FILTER_BAR_BACKEND` and `FILTER_BAR_DASHBOARD` override the two URLs, `FILTER_BAR_EMAIL`, `FILTER_BAR_PASSWORD`, `FILTER_BAR_PROJECT` and `FILTER_BAR_TOKEN` the account and the project. `FILTER_BAR_BROWSER=webkit` runs the same checks on Safari's engine. `PLAYWRIGHT_MODULE` and `CHROMIUM_PATH` point the script at another Playwright install or browser.

The same checks run in a desktop browser and on an emulated phone (iPhone 14, touch), side by side: excluding a service, attribute values from the suggestions, editing the query as text without cutting it off, changing a value in place with the best match on Enter, several filters on one field with the notice when nothing can match them, Clear and Undo, saving and applying a personal filter, filters remembered on the next visit without an extra step for Back, each endpoint keeping its own, and the operators, attributes and suggestions of the organization's **Logs** with the link into the project. It then opens every page with a filter bar and checks that nothing scrolls sideways, the bar has room and the suggestions stay on the screen, and on the phone that the text is large enough for iOS not to zoom in and the buttons are large enough to tap. It fails on any page error or console error and writes screenshots to the output directory.
