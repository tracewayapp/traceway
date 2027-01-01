# Organization, projects, access and settings

## Organizations and projects

- An **organization** owns projects, dashboards, teams, schedules, escalation policies and status pages. A user can belong to several organizations with a separate role in each.
- Each **project** belongs to one organization. Members can read all of its projects. To switch projects or create one, open the project picker at the top of the sidebar. **New Project** requires an organization role of `user`, `admin` or `owner`.
- **Frameworks**: a backend project is always **OpenTelemetry**, whatever the language. Browser projects are React, Svelte, Vue.js or jQuery, and mobile projects are Flutter, React Native, Android or iOS. Browser and mobile projects get a smaller sidebar with no endpoints, tasks, profiles, AI traces or monitors. They have Issues, Sessions, Traces, Logs, Metrics (their dashboards), SLOs, Alerts, On-Call, SDK Setup and Data Collection, and browser projects also have Visitor Paths.
- Start with one backend project for APIs, workers, scheduled jobs, AI calls and host metrics. Give each service a distinct `service.name`. Create one project per deployed browser app and independently released mobile app. Use separate organizations when groups must have different read access.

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

Open **Dashboard** in the project sidebar for a summary of the last 24 hours.

- **Starred** widgets from dashboards, always over the last 24 hours. They can be reordered, resized and unstarred.
- **Endpoints** (backend projects): the worst endpoints by impact over 24 hours (Good ones hidden), with Calls, Typical (P50), Slow (P95) and Impact.
- **Browser and mobile projects** show sessions, the share without errors, errors and recent sessions. The performance tile shows p75 Largest Contentful Paint for browsers or p75 cold start time for Flutter, Android and iOS. The React Native SDK doesn't report cold start time.
- **Issues**: the 10 latest issues in 24 hours, messages excluded.
- **Connect Your Application** appears for projects with no data during the organization's first 72 hours. After sending data, select **Check Again**. The steps remain available under **SDK Setup**.

For the first project, choose **Set Up Projects** on the empty dashboard (`/setup`). To add projects to an existing organization, use `/setup?mode=add` or **Add Projects with Your Agent** on `/organization/projects`. Setup links include `organizationId` when an organization is already selected.

From an agent, the same question is the `whats_broken` recipe: recent exceptions, error logs and the worst endpoints by impact.

## Organization views (`/organization`)

Select **Overview** under the organization name in the project picker. It appears for every member when the organization has at least two projects. After login, you land here if your first organization has several projects. Otherwise, you go straight to the project dashboard.

| Page | What it shows |
|---|---|
| **Overview** | The last 24 hours for each project, with open pages, down monitors and exhausted SLO budgets. Projects that need attention appear first. |
| **Issues** | Issues from every project in the range (24 hours by default), with the project, trend, events and last seen |
| **Traces** | Requests that pass through more than one project, with the time each service spent in them |
| **Logs** | One stream of log lines from every project |
| **Dashboards** | Every dashboard of the organization and the projects that show it |
| **Service Map** | Which service calls which, and the databases, queues and hosts they depend on |
| **Monitors** | Every monitor with status, 30-day uptime and latency, and the incident history across monitors and status pages (3 months by default) |
| **On-Call** | Pages from every project (1 month by default), filtered by status and searchable, refreshed every minute |
| **Organization Settings** | See below. Owners and admins only. |

**Servers** on **Overview** shows hosts that reported metrics during the last 30 minutes. Each row represents one `server_name` in one project. Filter by health or project, group by project or Kubernetes cluster, and select a row to open the server's dashboard.

- **Stale** means no metric for three minutes. Otherwise the latest values determine the state.
- **Critical** means CPU or memory at least 95%, or disk at least 90%.
- **Warning** starts at 80% CPU, 85% memory or 80% disk. Other fresh servers are **Healthy**.

After seven days without host metrics the server list disappears. Organizations with only browser or mobile projects have neither **Servers** nor **Monitors**.

## Coding Agents

Open **Coding Agents** at the top of the project or organization sidebar to connect an agent or manage existing logins. The default is **All folders · Read only**. Under **Advanced**, **Only in one code folder** sets a default project with `?project=<project-id>`. The agent can still read every project the account can access.

Each login has its own row. When names repeat, check the short ID and last sign-in or refresh time before choosing **Remove**. Removal signs out that login and leaves the server in the agent’s settings. Tokens issued before the upgrade may work for up to 15 more minutes.

## SDK Setup (`/connection`)

Choose how to send telemetry from your application to the current project.

<!-- cli -->
- **AI** provides a setup prompt and the command `npx skills add tracewayapp/skills --all` to install the `traceway-setup` skill.
<!-- mcp -->
- **AI** provides a setup prompt for the `traceway-setup` skill.
<!-- end -->
- **Manual** shows the project token and setup steps. For a backend, select the language and framework to get the OTLP endpoint and exporter settings. For browser and mobile apps, use the SDK snippet and pass `baseUrl` if self-hosting.

Use the bundler's public prefix for browser variables, `--dart-define-from-file` for Flutter, `local.properties` and `buildConfigField` for Android, or `Traceway.xcconfig` and `Info.plist` for iOS. Expo uses `EXPO_PUBLIC_` in `.env.local`. React Native replay requires a rebuilt app and, with Expo, a development build.

For source maps, open **SDK Setup > Manual**. Select **Node.js** in an OpenTelemetry project to reveal **Source Map Upload**. Browser and React Native projects show that card directly. Flutter, Android and iOS use **Symbol Upload**.

New browser, Flutter, Android and iOS projects already have an upload token. If the project has none, select **Generate Upload Token**. Store it in CI. Regenerating it invalidates the previous one. Read-only members cannot see or generate it.

## Account (`/account`)

Per-person settings, opened from your name at the bottom of the sidebar:

- **Personal Access Tokens**: name, prefix, access, created, last used, expires. Access is **Read only** (`twp_`, the default, can be non-expiring) or **Read and write** (`tww_`, expires within 1 to 90 days, and only writes where an admin turned on Agent Access). A token is shown once.
- **Contact Methods** and **Notification Rules** for on-call (`on-call.md`).
- **Preferences**: the dashboard's language.

## Organization Settings (`/settings`, owners and admins)

Open the gear next to the organization in the project picker. Owners and admins can also open **Organization Settings** from the organization's sidebar.

- **Organization Details**: the name, and the timezone (**Update Timezone**), which sets the timestamps every member sees and the default for new schedules.
- **Team Members**: name, email, role, status, per-project role overrides. **Pending Invitations**. Invitations carry a role.
- **Agent Access**: the **Allow agent writes** switch and the **Agent activity** log (when, who, credential, project, action, result). See below.

For project settings, select **Project Settings** in the project's sidebar or the pencil beside its name in the picker. Owners and admins can edit the name, framework, healthcheck filters, profile labels and AI flagged terms here. Browser and mobile SDK rules and captures have their own **Data Collection** page (see `data-collection.md`).

## How agents get access

<!-- cli -->
The `traceway` CLI and `/mcp` server read product data. The CLI has a separate setup flow. `traceway setup apply` submits an approved project plan with a `tws_` setup token. For regular access use a browser device login, `--password` or a personal access token.
<!-- mcp -->
Connect to `/mcp` with OAuth or a personal access token to read product data. A separate setup token authorizes an approved project setup plan.
<!-- end -->

An agent write requires all three conditions.

<!-- cli -->
1. Use a write credential, such as a `traceway-write` login, a `tww_` token or OAuth with write scope on `/mcp/write`.
<!-- mcp -->
1. Connect to `/mcp/write` with OAuth write scope or a `tww_` token.
<!-- end -->
2. An owner or admin enables **Organization Settings > Agent Access > Allow agent writes** in the selected project's organization.
3. The person behind the credential has the role required for the action.

| Who | Allowed changes |
|---|---|
| Any member | Acknowledge and resolve pages, create schedule overrides, manage personal contact methods and notification chains, create personal read tokens |
| Project writers | Archive or unarchive issues, mark endpoints slow, manage monitors, SLOs, alert channels and rules, run monitors, create or edit post-mortems, change SDK collection rules |
| Organization writers | Import dashboards. Applying one also requires write access to the project. |
| Owners and admins | Manage status pages, teams, schedules and escalation policies |

Remote collection rules can enable streaming, full-session replay and `maskAllInputs: false` within the limits of the app and plan. This applies to browser, Flutter, Android, iOS and React Native projects. See the `traceway-write` skill before changing these settings.

Agents can only access specific routes. Owners and admins can look up members to identify responders. Member changes, organization and project settings, token revocation, new write tokens, public incident updates, status page logos and targeted SDK captures require the dashboard.

**Agent activity** records agent writes and attempts blocked by the organization switch for 90 days. A [dashboard share link](metrics-and-dashboards.md#sharing-and-embedding-a-dashboard) counts as a read. A read credential can issue one if its owner has project write access.

| Task | CLI | MCP tool |
|---|---|---|
| List projects | `traceway projects list` | `list_projects` |
| Pick the current project | `traceway projects use <id>` | Pass `project_id` on a project-scoped tool to override the default |
