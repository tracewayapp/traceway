# Filter bar E2E

Use a disposable local instance on a trusted network. The test sends logs and requests from three test services, creates a paused monitor and saves a personal filter for each browser. Keep it away from shared and production data.

## Start the services

1. Build [the embedded example](../../examples/devtesting-embedded/README.md) and run its binary in an empty temporary directory. It seeds the test account and projects. The backend listens on port 8082 by default.
2. In `frontend/`, run `npm ci`, then `npm run build`. Start the dashboard with `TRACEWAY_API_PROXY=http://127.0.0.1:8082 npm run preview -- --host 127.0.0.1 --port 5180`.
3. Install Playwright from the repository root with `(cd testing/shop/traffic && npm ci && npx playwright install chromium)`.

## Prepare a fresh database

Two pages show their filter bars only when they have data. Without these steps, the test times out waiting for a combobox on **Metrics** or the organization **Overview**.

1. Sign in at [the local dashboard](http://127.0.0.1:5180) with `admin@localhost.com` and password `admin`. Open **Backend API** and select **Metrics > Browse Dashboards & Templates > OTelemetry Server Agent**.
2. Send a CPU measurement before each run. **Overview** lists servers that reported metrics in the last 30 minutes. On an idle instance, the test will time out once the sample ages out. This command uses the embedded project's default token.

```bash
curl -fsS http://127.0.0.1:8082/api/otel/v1/metrics \
  -H 'Authorization: Bearer backend-dev-token' \
  -H 'Content-Type: application/json' --data-binary @- <<JSON
{
  "resourceMetrics": [{
    "resource": {"attributes": [{"key":"service.name","value":{"stringValue":"filter-test"}}]},
    "scopeMetrics": [{"metrics": [{
      "name": "system.cpu.utilization",
      "unit": "1",
      "gauge": {"dataPoints": [{
        "timeUnixNano": "$(date +%s)000000000",
        "asDouble": 0.75,
        "attributes": [{"key":"state","value":{"stringValue":"idle"}}]
      }]}
    }]}]
  }]
}
JSON
```

## Run the test

From the repository root, run `node testing/filter-bar/e2e.mjs ../filter-bar`. The last argument sets the screenshot directory. Stop the dashboard and the embedded binary when you finish.

The test runs side by side on desktop and an emulated iPhone 14. It checks suggestions, text editing, exclusions, conflicting conditions, Clear and Undo, saved filters, per-endpoint history and links from organization logs to project logs. It also checks layout, tap targets, input size and browser errors.

| To change | Environment variables |
|---|---|
| Local services | `FILTER_BAR_BACKEND`, `FILTER_BAR_DASHBOARD` |
| Account | `FILTER_BAR_EMAIL`, `FILTER_BAR_PASSWORD` |
| Project name and ingest token | `FILTER_BAR_PROJECT`, `FILTER_BAR_TOKEN` |
| Browser | `FILTER_BAR_BROWSER=webkit` for WebKit after installing it with Playwright |
| Local installations | `PLAYWRIGHT_MODULE`, `CHROMIUM_PATH` |
