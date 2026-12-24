# Organization pages E2E

Runs against disposable local services. The script sends traces and logs into three projects of the embedded demo (**Shoply Storefront**, **Backend API** and **Traceway Monitoring**), all named after the run, and creates one dashboard, which it deletes at the end. Do not point it at shared or production data.

1. Build `examples/devtesting-embedded` and run its binary in an empty temporary directory. Its Traceway backend listens on 8082 and seeds the test account and projects.
2. In `frontend`, build and run `npm run preview -- --host 127.0.0.1 --port 5180` with `TRACEWAY_API_PROXY=http://127.0.0.1:8082`.
3. Install the existing Playwright harness: `cd testing/shop/traffic && npm ci && npx playwright install chromium`.
4. From the repository root run `node testing/organization-explore/e2e.mjs ../organization-explore`.
5. Stop the dashboard and the embedded binary after testing.

`ORG_EXPLORE_BACKEND` and `ORG_EXPLORE_DASHBOARD` override the two URLs (defaults `http://localhost:8082` and `http://localhost:5180`). `PLAYWRIGHT_MODULE` and `CHROMIUM_PATH` point the script at another Playwright install or browser.

The runner checks, in a desktop browser: the sidebar links of the four pages; **Logs** (search, counts per project, paging, one project, the level filter, Back, a reload, the way to the trace and to the project's own logs); **Traces** (requests across projects, the failed one, any number of projects, sorting, opening one); **Service Map** (services, databases and hosts with their calls and failures, the connections of a chosen service, the way to its traces, tiles and cards, the paused dots, both kept after a reload and used on a trace); **Dashboards** (a refused and a created dashboard shown in two projects, search); and the **service map of a trace** (where it started, choosing a service or a call opens its span, no map for a request that called nothing). It also checks that **Organization Settings** stay at the organization level from the picker, the sidebar, a bare `/settings` and a link that names a project, and that the version sits in the sidebar and not in the account menu. On an emulated phone in dark mode: the sidebar and all pages without sideways scrolling, and the project's name in the header opening the project picker. It fails on any page error or console error and writes screenshots to the output directory.
