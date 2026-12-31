# Organization, projects, access and settings

## Organizations and projects

- An **organization** is the tenant. It owns members and roles, projects, dashboards, teams, schedules, escalation policies and status pages. Nothing is shared across organizations. A user can belong to several, with one role in each.
- A **project** is one application boundary and belongs to exactly one organization. Telemetry is isolated per project, and almost every page is scoped to the current project. Switch projects from the project picker at the top of the sidebar, where projects are grouped under their organization. **New Project** at the bottom of the picker adds one.
- **Frameworks**: a backend project is always **OpenTelemetry**, whatever the language. Browser projects are React, Svelte, Vue.js or jQuery, and mobile projects are Flutter, React Native, Android or iOS. Browser and mobile projects get a smaller sidebar with no endpoints, tasks, profiles, AI traces or monitors. They have Issues, Sessions, Traces, Logs, Metrics (their dashboards), SLOs, Alerts, On-Call, Connection and Data Collection, and browser projects also have Visitor Paths.
- **Recommended split**: one backend project for all server-side signals (APIs, workers, schedulers, AI calls, logs, metrics, the host agent), with a distinct `service.name` per process. One project per independently deployed browser app and per independently released mobile app. Prefer more projects over more organizations: the organization views, dashboards, on-call and status pages are all organization-wide.

## Roles

| Role | Access |
|---|---|
| `owner` | Everything, including managing the organization |
| `admin` | Everything in every project, plus members, settings, teams, schedules, policies and status pages |
| `user` | Read and write in the organization's projects |
| `readonly` | Read only. Can still acknowledge and resolve on-call pages and create schedule overrides. |

Admins can override the role per project for `user` and `readonly` members (**Organization Settings > Team Members**, expand a member). Owners and admins always have full access. The **effective role** on a project is the owner or admin role, else the override, else the organization role. A read-only effective role hides the project token.

A token or agent login never has more access than the person who created it.

## Home page (`/`)

The project's landing page (**Dashboard** in the sidebar). It answers "is anything wrong right now?":

- **Starred** widgets from dashboards, always over the last 24 hours. They can be reordered, resized and unstarred.
- **Endpoints** (backend projects): the worst endpoints by impact over 24 hours (Good ones hidden), with Calls, Typical (P50), Slow (P95) and Impact.
- **Browser and mobile projects** show the last 24 hours of sessions, sessions without errors, errors, and Largest Contentful Paint (web) or cold start (apps) at P75, with the latest sessions.
- **Issues**: the 10 latest issues in 24 hours, messages excluded.
- During an organization's first 72 hours, a project with no data yet shows **Connect Your Application** with setup steps and **Check Again**. After that an empty project shows its empty dashboard, and the setup steps stay on the **Connection** page. An account with no projects shows **Create Your First Project** with **Set Up Projects**, which opens the guided setup at `/setup`. An organization that already has projects adds more at `/setup?mode=add` (titled **Add Projects**, with the AI and Manual tabs): the page at `/organization/projects` has an **Add Projects with Your Agent** button for it, and `traceway setup apply` links `/setup?mode=add&organizationId=<id>` to review and approve a plan.

From an agent, the same question is the `whats_broken` recipe: recent exceptions, error logs and the worst endpoints by impact.

## Organization views (`/organization`)

For organizations with more than one project: open the organization's **Overview** in the project picker. The sidebar then lists the organization's pages. Login lands here when the first organization has several projects. A single-project organization has no organization pages. Every member can open them, read-only included, and they only show projects the person can already see. If one project cannot be read, the rest still render with a notice.

| Page | What it shows |
|---|---|
| **Overview** | A card per project with its last 24 hours and what is wrong right now (open pages, monitors down, SLOs out of error budget), the ones that need attention first. Below them **Servers**: every server reporting metrics in the last 30 minutes, one row per `server_name` per project: CPU, memory, disk, network, last signal, and host, OS, cloud and Kubernetes details. Health: **Critical** (CPU or memory 95% or more, disk 90% or more), **Warning** (CPU 80%, memory 85%, disk 80%), **Stale** (nothing for 3 minutes), **Healthy**. Filter by health and project, group by project or Kubernetes cluster. A row opens that server's dashboard. Needs host metrics from the OTel Agent or a collector. |
| **Issues** | Issues from every project in the range (24 hours by default), with the project, trend, events and last seen |
| **Traces** | Requests that pass through more than one project, with the time each service spent in them |
| **Logs** | One stream of log lines from every project |
| **Dashboards** | Every dashboard of the organization and the projects that show it |
| **Service Map** | Which service calls which, and the databases, queues and hosts they depend on |
| **Monitors** | Every monitor with status, 30-day uptime and latency, and the incident history across monitors and status pages (3 months by default) |
| **On-Call** | Pages from every project (1 month by default), filtered by status and searchable, refreshed every minute |
| **Organization Settings** | See below. Owners and admins only. |

The Servers list and Monitors are hidden when every project is a browser or mobile app.

## Connection (`/connection`)

The setup guide for the current project: the project token, the OTLP endpoint and the snippet for the chosen language and framework. The install commands name the current SDK version. The start code takes the project `token` and, for self-hosted servers, `baseUrl`. The guide shows where to put these values (`.env` with the bundler's public prefix, Flutter `.env` with `--dart-define-from-file`, Android `local.properties` with `buildConfigField`, iOS `Traceway.xcconfig` with `Info.plist` keys, React Native `.env.local` with Expo's `EXPO_PUBLIC_` prefix). The React Native install step also runs `pod install` and says that session replay needs a rebuilt app, and with Expo a development build. Two tabs:

- **AI**: install the skills with `npx skills add tracewayapp/skills --all` and paste a ready-made prompt with the URL and token. The `traceway-setup` skill instruments the application.
- **Manual**: step-by-step setup.

Browser, Flutter, Android and iOS projects also get **Source Map Upload** (browser) or **Symbol Upload** (Flutter, Android and iOS) with the project's upload token for CI, hidden from read-only members. The token exists from the moment the project is created (and `traceway setup` can write it into an env file when the plan asks); regenerating it invalidates the old one.

## Account (`/account`)

Per-person settings, opened from your name at the bottom of the sidebar:

- **Personal Access Tokens**: name, prefix, access, created, last used, expires. Access is **Read only** (`twp_`, the default, can be non-expiring) or **Read and write** (`tww_`, expires within 1 to 90 days, and only writes where an admin turned on Agent Access). A token is shown once.
- **Contact Methods** and **Notification Rules** for on-call (`on-call.md`).
- **Preferences**: the dashboard's language.

## Organization Settings (`/settings`, owners and admins)

Stacked sections, with an organization switcher for people who manage several:

- **Organization Details**: the name, and the timezone (**Update Timezone**), which sets the timestamps every member sees and the default for new schedules.
- **Team Members**: name, email, role, status, per-project role overrides. **Pending Invitations**. Invitations carry a role.
- **Agent Access**: the **Allow agent writes** switch and the **Agent activity** log (when, who, credential, project, action, result). See below.

Per-project settings are in **Project Settings** in the project's sidebar (owners and admins), or behind the pencil next to the project in the project picker: **Project** (name, framework), **Healthchecks** (drop healthy healthcheck requests, extra healthcheck paths), **Profiles** (extra pprof labels), **AI** (flagged term packs and custom terms), and the **Danger Zone**. Remote SDK config (rules and captures) is not here: browser, Flutter, Android and iOS projects have a **Data Collection** page in the sidebar, see `data-collection.md`.

## How agents get access

<!-- cli -->
- The `traceway` CLI and the `/mcp` server are **read only** for product data. The one exception is `traceway setup apply`, which submits an approved project setup plan with a `tws_` setup token. Logins use a browser device flow, `--password`, or a personal access token.
<!-- mcp -->
- The `traceway` CLI and the `/mcp` server are **read only** for product data. The one exception is `traceway setup apply`, which submits an approved project setup plan with a `tws_` setup token. An MCP client connects with OAuth or a personal access token.
<!-- end -->
- **Writes are opt in at three levels**, all of which must agree:
  1. A write credential: a `tww_` token, a `traceway-write` login, or the `/mcp/write` server.
  2. An organization owner or admin turns on **Organization Settings > Agent Access**.
  3. The person behind the credential has the role the change needs, as in the dashboard. A `readonly` member can still acknowledge and resolve pages, but not make the other writes.
- Agent credentials reach an explicit set of HTTP routes. Agents can configure monitors, status pages, alert channels/rules, teams, schedules, overrides, escalation policies, their own contact methods and personal notification chains, and create read-only personal access tokens for their own account. Organization member listing is available to admins for resolving responder IDs. Account identity, member mutations, revoking tokens, creating write tokens and organization settings still refuse them, as do recording status page incidents, posting public timeline updates, uploading status page logos and starting SDK captures. Each permitted write retains the dashboard role checks and requires Agent Access.
- A host application can use a read token to issue an expiring dashboard link for an authorized viewer; issuing one is not an agent write. [Sharing and embedding a dashboard](metrics-and-dashboards.md#sharing-and-embedding-a-dashboard)
- Every agent write, accepted or refused by the switch, is in the agent activity log for 90 days.

The writes agents can make are archiving and unarchiving issues, acknowledging and resolving pages, enabling, disabling and snoozing alert rules, running a monitor, creating and editing post-mortems, marking an endpoint slow, and creating, replacing, reordering and deleting a browser, Flutter, iOS or Android project's remote SDK config rules. Those rules can stream breadcrumbs for every visitor, turn on full-session replay and switch input masking off (`maskAllInputs: false`), within the app's `init()` ceilings and the plan, so an admin who turns on Agent Access allows that too. The `traceway-write` skill covers how to make these writes safely.

| Task | CLI | MCP tool |
|---|---|---|
| List projects | `traceway projects list` | `list_projects` |
| Pick the current project | `traceway projects use <id>` | the `project_id` param on any tool |
