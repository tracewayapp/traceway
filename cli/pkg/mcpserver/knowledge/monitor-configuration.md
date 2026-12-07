# Configure uptime monitors

List the project's monitors with `monitors list` and inspect a specific monitor with `monitors show <id>`. A monitor runs on a schedule. Its consecutive failure threshold controls when a failed check opens an incident.

<!-- cli -->
Use `traceway-write monitors create --file monitor.json --yes`, `traceway-write monitors update <id> --file monitor.json --yes`, or `traceway-write monitors delete <id> --yes`. Validate the request envelope offline with `traceway-write monitors validate create --file monitor.json`.
<!-- mcp -->
Use `create_check`, `update_check` or `delete_check` with the selected `project_id`. Pass the monitor document as `data` for create and update. Update and delete also take the monitor's numeric `id`.
<!-- end -->

An HTTP monitor for a health endpoint can use this document.

```json
{
  "name": "Service health",
  "checkType": "http",
  "intervalSeconds": 60,
  "timeoutSeconds": 5,
  "failureThreshold": 2,
  "config": {"url": "https://example.com/health", "method": "GET", "followRedirects": true, "assertions": {"statusCodes": [200]}}
}
```

The interval is 30–86400 seconds, timeout is 1–120 seconds, and failure threshold is 1–10. The dashboard defaults are 60 seconds, 30 seconds and 2 consecutive failures. The dashboard also enables HTTP redirects. In an API or tool request, omitting `followRedirects` stops the probe at the first redirect. Traceway Cloud supports HTTP and TCP monitors against public targets.

| Type | Probe configuration |
|---|---|
| HTTP | Required `url`. Optional `method`, `headers`, `auth`, `body`, `bodyContentType`, `followRedirects` and `skipTlsVerify`. Under `assertions`, use `statusCodes`, `bodyContains`, `bodyRegex`, `maxResponseTimeMs` or `tlsMinDaysRemaining`. |
| TCP | Required `host` and numeric `port`. Optional `useTls`, `tlsMinDaysRemaining`, `sendPayload` and `expectContains`. |
| Browser | An agent can manage an existing monitor’s name, schedule and state or run its saved test. Always omit `config` on update. |

Playwright tests execute code with the runner’s permissions. A person must write the test, test it manually, review it and create the browser monitor by hand in the dashboard. Changes to its script or environment follow the same review process. Agent credentials receive 403 when creating a browser monitor (even paused) or submitting any config for an existing browser monitor.

Treat credentials in headers, auth, scripts and environment values as secrets.

For updates, read the current check and resend its name, interval, timeout and failure threshold. Omit `config` to keep the stored probe settings, including credentials. Supply a complete config only to replace those settings. Its type is fixed. Set `enabled` to false to pause or true to resume. Omitting it preserves the current setting on update and enables a new monitor on creation. Read back the saved monitor to verify. Use `monitors run <id>` when the user requests an immediate run.

Before confirming deletion, identify any status pages that display the monitor and name them to the user. If you cannot inspect the status pages, ask the user to check their assignments in the dashboard. Deletion removes the monitor from those pages, deletes its queued and claimed run records and incidents, and resolves its open check-down pages.
