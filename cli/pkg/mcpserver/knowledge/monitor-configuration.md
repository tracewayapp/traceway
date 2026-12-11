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

## Configure status pages

A status page publishes the uptime of 1 to 50 monitors at `/status/<slug>`, or on its custom domain, with no login. It belongs to the organization, and writing one needs an organization admin or owner. There is no single-page read, so the list is what an update reads from: it returns every page with its `checkIds`, slug, visibility and custom domain.

<!-- cli -->
List with `traceway status-pages list --organization N`, then create, replace or delete with `traceway-write status-pages create --organization N --file status-page.json --yes`, `traceway-write status-pages update <id> --organization N --file status-page.json --yes` and `traceway-write status-pages delete <id> --organization N --yes`. Validate the request offline with `traceway-write status-pages validate create --organization N --file status-page.json`.
<!-- mcp -->
List with `list_status_pages`, then create, replace or delete with `create_status_page`, `update_status_page` and `delete_status_page`, passing the selected `project_id` and the `organization_id`. Pass the page document as `data` for create and update; update and delete also take the page's numeric `id`.
<!-- end -->

```json
{
  "name": "Acme status",
  "slug": "acme-status",
  "isPublic": true,
  "checkIds": [12, 34],
  "description": "Live availability of Acme services",
  "customDomain": "status.acme.com"
}
```

Rules the server enforces: `name` (up to 200 characters) and `checkIds` are required; the slug is 3 to 60 lowercase letters, digits and hyphens, unique across the instance; `checkIds` holds 1 to 50 monitor IDs that belong to the same organization; `description` is up to 500 characters; `customDomain` is a bare hostname such as `status.acme.com`, unique, and never the host Traceway itself runs on.

Two things to state to the user before saving:

- **Visibility**: an omitted or false `isPublic` saves a private page whose public address answers 404. `isPublic` true publishes the page for anyone to read, at `/status/<slug>` and at the custom domain.
- **Update is a full replacement**: resend `name`, `slug`, `isPublic`, `checkIds`, `description` and `customDomain` exactly as they should be saved. Changing `slug` or `customDomain` changes the page's public address.

Recording incidents and posting public timeline updates stays in the dashboard: those are public content, so a person should decide what the world reads. The logo upload is dashboard-only too. Deleting a status page deletes the manual incidents recorded on it; monitor incidents survive without the page.
