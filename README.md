<p align="center">
  <a href="https://tracewayapp.com/giving"><img src="./.github/banners/coffee-on-us.png" alt="Your next coffee is on us. Using Traceway, self-hosted or on Cloud? Tell us how it's going and we'll send you a coffee to say thanks. Until January 7, 2027." width="880" /></a>
</p>

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="Traceway%20Logo%20White.png" />
    <source media="(prefers-color-scheme: light)" srcset="Traceway%20Logo.png" />
    <img src="Traceway Logo.png" alt="Traceway Logo" width="200" />
  </picture>
</p>

<p align="center">
  <sub>Built on <img src="./docs/public/otel.png" height="14" alt="OpenTelemetry" /> <b>OpenTelemetry</b></sub>
</p>

<h3 align="center">OpenTelemetry-native observability. Open source. Self-hosted in 90 seconds.</h3>

<p align="center">
  <a href="https://opentelemetry.io"><img alt="OTel-First" src="https://img.shields.io/badge/OTel--First-Native%20OTLP%2FHTTP-425CC7?logo=opentelemetry&logoColor=white" /></a>
  <a href="https://github.com/tracewayapp/traceway/blob/main/LICENSE"><img alt="MIT License" src="https://img.shields.io/badge/100%25%20Open%20Source-MIT-22c55e" /></a>
  <a href="https://docs.tracewayapp.com/server"><img alt="Self-Host" src="https://img.shields.io/badge/Self--Host-one%20docker%20run-2496ed?logo=docker&logoColor=white" /></a>
  <a href="https://discord.gg/RZq9NT62nc"><img alt="Join us on Discord" src="https://img.shields.io/badge/Discord-Join%20the%20community-5865F2?logo=discord&logoColor=white" /></a>
</p>

<p align="center">
  <a href="https://tracewayapp.com">Website</a> · <a href="https://docs.tracewayapp.com/client">Docs</a> · <a href="https://cloud.tracewayapp.com">Cloud</a> · <a href="https://discord.gg/RZq9NT62nc">Discord</a>
</p>

---

Traceway is an **OpenTelemetry-native** observability platform. It combines **logs, traces, metrics, real user monitoring (RUM) with session replay, exceptions, AI tracing, and on-call paging** in one place. Point an OTLP exporter at it and you're in business. No Collector, no glue code, no per-language vendor SDK.

**MIT licensed. No BSL. No "open core."** Every feature is in the box. Self-host it for free, or run it on [Traceway Cloud](https://cloud.tracewayapp.com) if you'd rather not babysit infra.

<table width="100%">
<tr>
<td width="50%" valign="top"><img alt="Traceway Issues" src="./.github/screenshots/issues.png" /></td>
<td width="50%" valign="top"><img alt="Traceway Endpoints" src="./.github/screenshots/endpoints.png" /></td>
</tr>
</table>

<p align="center">
  <a href="https://discord.gg/RZq9NT62nc"><b>👋 Join the Traceway Community on Discord →</b></a><br>
  <sub>Chat with the team, shape the roadmap, get help, and meet other folks running Traceway in production.</sub>
</p>

## What's in the box

All of it. One MIT repo, no paid tier holding the good parts back.

- **Logs**: trace-linked, sub-second search, LogQL
- **Traces**: one waterfall across every service, TraceQL
- **Span explorer**: filter every span by any attribute
- **Endpoints**: P50/P95/P99, Apdex, impact score
- **Metrics**: host, runtime, custom
- **Dashboards**: templates, PromQL, LogQL and TraceQL, Grafana import, embeddable
- **Exceptions**: grouped into ranked issues
- **Symbolication**: source maps, dSYM, R8, Dart
- **Mobile crashes**: native crashes, ANRs, app hangs
- **Profiling** _(experimental)_: flame graphs, version diffs
- **RUM**: Core Web Vitals from every visit
- **Release regressions**: one alert when a release gets slower
- **Session replay**: web, Flutter, iOS, Android
- **Visitor paths**: the routes sessions take through your app, step by step
- **Remote SDK config**: change what clients collect, no new build
- **AI tracing**: OpenTelemetry GenAI and OpenInference support, with cost, tokens, and latency per model
- **AI conversations**: chat replay with tool calls, per-user analytics
- **AI outlier finder**: conversations above P95 cost or length
- **AI anomaly alerts**: runaway cost per call or conversation, flagged content
- **Background jobs**: every run, traced
- **Uptime monitors**: HTTP, TCP, browser checks
- **Status pages**: public, branded, on your domain
- **Incidents & post-mortems**: public updates, internal write-ups
- **Alerts**: Slack, email, webhook, GitHub, Telegram, Pushover
- **On-call**: schedules, overrides, escalations, SMS
- **SLOs**: [PromQL, LogQL and TraceQL objectives](https://docs.tracewayapp.com/learn/slos#promql-and-logql-objectives), error budgets, burn-rate alerts
- **Fleet overview**: every server, every project, one page
- **Kubernetes**: one `kubectl apply` per cluster
- **Agent skills, CLI, MCP**: your agent debugs production
- **Auto-fix**: error in, pull request out
- **[AI SRE agent](https://github.com/tracewayapp/traceway-ai-sre-agent)**: answers error alerts and pages with tested pull requests
- **SSO**: Google, GitHub, any OIDC provider
- **Self-hosting**: one container, or ClickHouse at scale

33 products. You were about to buy most of them separately. [See what you stop paying for](#why-traceway).

## Why Traceway

- **One system, not a stack to assemble.** A trace links to its logs, an error to its session replay, an alert to the issue behind it. One data model, one login, one bill or none.
- **OpenTelemetry end to end.** Backends export OTLP/HTTP straight to Traceway from any OTel SDK, with no Collector in between. Browser and mobile apps are OpenTelemetry too.
- **MIT, all of it.** No enterprise edition, and no feature held back for a paid plan.
- **Starts as one container.** Run a single image on a small server and move to ClickHouse and PostgreSQL when the volume asks for it.

Some of these send an invoice. The rest cost you weekends. One MIT repo replaces all of them: self-host it for $0, or pay one bill on [Traceway Cloud](https://cloud.tracewayapp.com).

| You replace | Because the box has |
| --- | --- |
| Sentry | Exceptions, symbolication, mobile crashes |
| Datadog, New Relic, Dash0 | Logs, traces, metrics, endpoints, automatic error detection (endpoints ranked by impact) |
| ELK Stack, Loki, HyperDX, VictoriaMetrics, VictoriaLogs, VictoriaTraces | Logs, traces and metrics, self-hosted in one container |
| Grafana Cloud | Dashboards |
| SpeedCurve | RUM, release regressions |
| LogRocket, PostHog, bitdrift | Session replay, visitor paths |
| Langfuse | AI tracing |
| Pingdom, Uptime Kuma | Uptime monitors |
| Statuspage | Status pages |
| PagerDuty | On-call |
| incident.io | Incidents & post-mortems |
| Nobl9 | SLOs |
| Resolve AI, Traversal, Cleric, Datadog Bits AI SRE | [AI SRE agent](https://github.com/tracewayapp/traceway-ai-sre-agent), agent skills, CLI, MCP |

## Self Hosted Quick Start

```bash
docker run -d --name traceway \
  -p 80:80 \
  -v traceway-data:/data \
  -e JWT_SECRET="$(openssl rand -hex 32)" \
  -e DUCKDB_MEMORY_LIMIT="2GB" \
  ghcr.io/tracewayapp/traceway:duckdb
```

Open `http://localhost/register`, create your account and a project, then point any OpenTelemetry SDK at it with the project token:

```bash
OTEL_EXPORTER_OTLP_PROTOCOL=http/protobuf
OTEL_EXPORTER_OTLP_ENDPOINT=http://localhost/api/otel
OTEL_EXPORTER_OTLP_HEADERS="Authorization=Bearer <project_token>"
```

That is the whole install: one prebuilt container with SQLite for accounts and settings and DuckDB for telemetry, no external databases. The images with ClickHouse and PostgreSQL, Docker Compose and production settings are in the [self-hosting docs](https://docs.tracewayapp.com/server). Every image is signed with Cosign.

## Embedded mode (inside your Go app)

Run Traceway inside your Go process. No Docker, no external databases, SQLite under the hood:

```bash
go get github.com/tracewayapp/traceway/backend/v2
```

```go
import tracewaybackend "github.com/tracewayapp/traceway/backend/v2"

func main() {
    go tracewaybackend.Run(
        tracewaybackend.WithPort(8082),
        tracewaybackend.WithDefaultUser("admin@localhost.com", "admin"),
        tracewaybackend.WithDefaultProject("My App", "opentelemetry", "dev-token"),
    )

    // ... start your app, point its OTel exporter to http://localhost:8082/api/otel/v1/traces
}
```

Open `http://localhost:8082`, log in, and hit your app to see traces appear. Full walkthrough in the [embedded mode guide](https://docs.tracewayapp.com/server/embedded-mode), or check the [working example](./examples/embedded-backend-otel).

## Supported Integrations

Traceway integrates with the tools you already use. Backends report over **OTLP/HTTP**, so any OpenTelemetry SDK works. Browser and mobile apps are OpenTelemetry too, through a custom Traceway SDK that adds remote capture balancing: what each client collects is tuned from the dashboard, without a new build. Metrics can be read back with PromQL: every project answers the Prometheus HTTP API, so Grafana can use it as a Prometheus data source ([PromQL and Grafana](https://docs.tracewayapp.com/learn/promql)). Logs answer LogQL the same way: every project serves the Loki HTTP API, so Grafana can use it as a Loki data source ([LogQL and Grafana](https://docs.tracewayapp.com/learn/logql)). Traces answer TraceQL through the Tempo HTTP API, so Grafana can search and open them as a Tempo data source ([TraceQL and Grafana](https://docs.tracewayapp.com/learn/traceql)).

> View the full list in the [documentation](https://docs.tracewayapp.com/client). Missing a framework? [Open an issue](https://github.com/tracewayapp/traceway/issues) to request it.

### Backend

OpenTelemetry is the integration path for every backend language. Point your OTLP exporter at Traceway and you are done.

<table>
<tbody>
<tr>
<td align="center" width="150"><a href="https://docs.tracewayapp.com/client/otel"><img src="./docs/public/otel.png" height="28" alt="OpenTelemetry" /><br/><b>OpenTelemetry</b></a></td>
<td align="center" width="150"><a href="https://docs.tracewayapp.com/client/otel/nodejs"><img src="./docs/public/node.png" height="28" alt="Node.js" /><br/><b>Node.js</b></a></td>
<td align="center" width="150"><a href="https://docs.tracewayapp.com/client/otel/nestjs"><img src="./docs/public/nestjs.png" height="28" alt="NestJS" /><br/><b>NestJS</b></a></td>
<td align="center" width="150"><a href="https://docs.tracewayapp.com/client/otel/nextjs"><img src="./docs/public/nextjs.png" height="28" alt="Next.js" /><br/><b>Next.js</b></a></td>
<td align="center" width="150"><a href="https://docs.tracewayapp.com/client/otel/hono"><img src="./docs/public/hono.png" height="28" alt="Hono" /><br/><b>Hono</b></a></td>
</tr>
<tr>
<td align="center" width="150"><a href="https://docs.tracewayapp.com/client/otel/cloudflare"><img src="./docs/public/cloudflare.png" height="28" alt="Cloudflare Workers" /><br/><b>Cloudflare</b></a></td>
<td align="center" width="150"><a href="https://docs.tracewayapp.com/client/otel/symfony"><img src="./docs/public/symfony.png" height="28" alt="Symfony" /><br/><b>Symfony</b></a></td>
<td align="center" width="150"><a href="https://docs.tracewayapp.com/client/otel/laravel"><img src="./docs/public/laravel.png" height="28" alt="Laravel" /><br/><b>Laravel</b></a></td>
<td align="center" width="150"><a href="https://docs.tracewayapp.com/client/otel/django"><img src="./docs/public/django.png" height="28" alt="Django" /><br/><b>Django</b></a></td>
<td align="center" width="150"><a href="https://docs.tracewayapp.com/client/otel/python"><img src="./docs/public/python.png" height="28" alt="Python" /><br/><b>Python</b></a></td>
</tr>
<tr>
<td align="center" width="150"><a href="https://docs.tracewayapp.com/client/otel/go"><img src="./docs/public/go.png" height="28" alt="Go" /><br/><b>Go</b></a></td>
<td align="center" width="150"><a href="https://docs.tracewayapp.com/client/otel/java"><img src="./docs/public/java.png" height="28" alt="Java" /><br/><b>Java</b></a></td>
<td align="center" width="150"><a href="https://docs.tracewayapp.com/client/otel/dotnet"><img src="./docs/public/csharp.png" height="28" alt="C# / .NET" /><br/><b>C# / .NET</b></a></td>
<td align="center" width="150"><a href="https://docs.tracewayapp.com/client/otel/rust"><img src="./docs/public/rust.png" height="28" alt="Rust" /><br/><b>Rust</b></a></td>
<td align="center" width="150"><a href="https://docs.tracewayapp.com/client/otel/ruby"><img src="./docs/public/ruby.png" height="28" alt="Ruby" /><br/><b>Ruby</b></a></td>
</tr>
<tr>
<td align="center" width="150"><a href="https://docs.tracewayapp.com/client/otel/php"><img src="./docs/public/php.png" height="28" alt="PHP" /><br/><b>PHP</b></a></td>
<td align="center" width="150"><a href="https://docs.tracewayapp.com/client/otel/elixir"><img src="./docs/public/elixir.png" height="28" alt="Elixir / Erlang" /><br/><b>Elixir / Erlang</b></a></td>
<td align="center" width="150"><a href="https://docs.tracewayapp.com/client/otel/cpp"><img src="./docs/public/cpp.png" height="28" alt="C++" /><br/><b>C++</b></a></td>
</tr>
</tbody>
</table>

Go applications use OpenTelemetry too. Point [opentelemetry-go](https://github.com/open-telemetry/opentelemetry-go) at the same OTLP endpoint. See the [OpenTelemetry guide](https://docs.tracewayapp.com/client/otel).

### Frontend

> Session Replay is included with every frontend integration, and with Flutter, iOS and Android too.

A full-stack framework has two halves and two Traceway projects. Next.js and Remix use the React integration below for the browser, SvelteKit uses Svelte, and Nuxt uses Vue. Their server half is a separate OpenTelemetry project from the table above. See [Project Structure](https://docs.tracewayapp.com/learn/projects).

<table width="100%">
<tbody>
<tr>
<td align="center" width="150"><a href="https://docs.tracewayapp.com/client/react"><img src="./docs/public/react.png" height="28" alt="React" /><br/><b>React</b></a></td>
<td align="center" width="150"><a href="https://docs.tracewayapp.com/client/vue"><img src="./docs/public/vue.png" height="28" alt="Vue" /><br/><b>Vue</b></a></td>
<td align="center" width="150"><a href="https://docs.tracewayapp.com/client/svelte"><img src="./docs/public/svelte.png" height="28" alt="Svelte" /><br/><b>Svelte</b></a></td>
<td align="center" width="150"><a href="https://docs.tracewayapp.com/client/jquery"><img src="./docs/public/jquery.png" height="28" alt="jQuery" /><br/><b>jQuery</b></a></td>
<td align="center" width="150"><a href="https://docs.tracewayapp.com/client/js-sdk"><img src="./docs/public/javascript.png" height="28" alt="JavaScript" /><br/><b>JavaScript</b></a></td>
</tr>
</tbody>
</table>

### Mobile

<table>
<tbody>
<tr>
<td align="center" width="150"><a href="https://docs.tracewayapp.com/client/flutter"><img src="./docs/public/flutter.png" height="28" alt="Flutter" /><br/><b>Flutter</b></a></td>
<td align="center" width="150"><a href="https://docs.tracewayapp.com/client/android"><img src="./docs/public/android.png" height="28" alt="Android" /><br/><b>Android</b></a></td>
<td align="center" width="150"><a href="https://docs.tracewayapp.com/client/ios"><img src="./docs/public/ios.png" height="28" alt="iOS" /><br/><b>iOS</b></a></td>
<td align="center" width="150"><a href="https://docs.tracewayapp.com/client/react-native"><img src="./docs/public/react.png" height="28" alt="React Native" /><br/><b>React Native</b></a></td>
</tr>
</tbody>
</table>

### AI

Traceway supports both OpenTelemetry GenAI and OpenInference over OTLP/HTTP. Model calls appear in **AI Traces** with the usage, cost, and conversation content your instrumentation supplies. OpenInference agent, retrieval, and tool steps appear alongside the model call in the span waterfall.

<table>
<tbody>
<tr>
<td align="center" width="150"><a href="https://docs.tracewayapp.com/learn/ai-tracing"><img src="./docs/public/otel.png" height="28" alt="OpenTelemetry GenAI" /><br/><b>OTel GenAI</b></a></td>
<td align="center" width="150"><a href="https://openinf.dev/"><img src="./docs/public/openinference.png" height="28" alt="OpenInference" /><br/><b>OpenInference</b></a></td>
<td align="center" width="150"><a href="https://docs.tracewayapp.com/client/openrouter"><img src="./docs/public/openrouter.png" height="28" alt="OpenRouter" style="filter: contrast(0.5);" /><br/><b>OpenRouter</b></a></td>
</tr>
</tbody>
</table>

## Screenshots

<table width="100%">
<tr>
<td width="50%" valign="top"><b>Logs: chart any attribute, save any search</b><br><img src="./.github/screenshots/logs.png" alt="Logs filtered to payments, with payment latency percentiles charted over time and a saved filter applied" /></td>
<td width="50%" valign="top"><b>Spans: search and chart latency</b><br><img src="./.github/screenshots/spans-explorer.png" alt="Span explorer with P50, P95 and P99 duration lines that step up after a deploy" /></td>
</tr>
<tr>
<td width="50%" valign="top"><b>Spans: latency distribution</b><br><img src="./.github/screenshots/spans-latency.png" alt="Durations of a cache lookup on a log scale, with cache hits and misses as two humps" /></td>
<td width="50%" valign="top"><b>Span waterfall</b><br><img src="./.github/screenshots/span-waterfall.png" alt="Spans" /></td>
</tr>
<tr>
<td width="50%" valign="top"><b>Metrics: application dashboard</b><br><img src="./.github/screenshots/metrics.png" alt="Metrics" /></td>
<td width="50%" valign="top"><b>Exceptions: fingerprinted & ranked</b><br><img src="./.github/screenshots/issues.png" alt="Exceptions" /></td>
</tr>
</table>

## Development

| Directory   | What it is                                                                                      |
| ----------- | ----------------------------------------------------------------------------------------------- |
| `backend/`  | Go 1.27 and Gin: OTLP ingest, REST API, notifications, migrations                               |
| `frontend/` | SvelteKit 2 and Svelte 5 dashboard                                                              |
| `cli/`      | The `traceway` command line, built for agents                                                   |
| `skills/`   | Agent skills for Claude Code, Cursor, Codex and any `SKILL.md`-compatible agent                 |
| `examples/` | [Embedded mode](./examples/embedded-backend-otel), OTel-instrumented apps, Kubernetes manifests |
| `docs/`     | Documentation site                                                                              |
| `website/`  | Landing page                                                                                    |

Storage is chosen at build time: SQLite by default, DuckDB for a columnar telemetry store in the same single binary, or ClickHouse and PostgreSQL for the standalone server.

```bash
cd backend && go build ./cmd/traceway                                        # SQLite, no dependencies
cd backend && CGO_ENABLED=1 go build -tags telemetry_duckdb ./cmd/traceway   # DuckDB telemetry
cd backend && go build -tags "transactional_pg telemetry_ch" ./cmd/traceway  # ClickHouse + PostgreSQL

cd backend && go test ./...                                                  # SQLite tests
./scripts/test-backend-pgch.sh                                               # ClickHouse + PostgreSQL tests, needs Docker
```

The `docker-compose*.yml` files in this repo build the images from source, for working on Traceway itself. [Build tags](https://docs.tracewayapp.com/server/build-tags) · [Contributing guide](https://docs.tracewayapp.com/server/contributing) · [Local setup](https://docs.tracewayapp.com/server/local-setup)

## Documentation

Full documentation at **[docs.tracewayapp.com](https://docs.tracewayapp.com/client)**:

- [**Client SDKs**](https://docs.tracewayapp.com/client): OpenTelemetry, Go, Node.js, Python, and more
- [**Self-Hosting**](https://docs.tracewayapp.com/server): Docker Compose and production deployment
- [**Concepts**](https://docs.tracewayapp.com/learn): How tracing, exception fingerprinting, metrics, and alerts work
- [**Real User Monitoring**](https://docs.tracewayapp.com/learn/rum): Page speed, sessions, replay and errors from real visitors, plus [best practices](https://docs.tracewayapp.com/learn/rum-best-practices) for setting up a frontend app
- [**Embedded Mode**](https://docs.tracewayapp.com/server/embedded-mode): Run Traceway inside your Go app
- [**Kubernetes**](https://docs.tracewayapp.com/client/otel/kubernetes): Instrument a whole cluster with the manifests in [`examples/kubernetes`](./examples/kubernetes)
- [**Organization Overview**](https://docs.tracewayapp.com/learn/organization-overview): Servers, issues, monitors, and on-call pages across every project, one sidebar click apart
- [**SLOs**](https://docs.tracewayapp.com/learn/slos): Objectives, error budgets and burn-rate alerting over endpoints, spans, tasks, monitors, metrics and crash-free sessions

## Community

Traceway is built in the open, and the **[Discord community](https://discord.gg/RZq9NT62nc)** is where it happens. Come say hi, whether you're kicking the tires, running it in production, or just curious. We use it to:

- 🗣️ **Talk through ideas**: feature requests, integration asks, roadmap input
- 🛟 **Help each other out**: setup, OTel wiring, deployment questions
- 🚀 **Show & tell**: share what you're building and how you're using Traceway
- 🐛 **Catch bugs early**: report issues and get fast feedback from maintainers
- 👀 **Get the inside scoop**: sneak peeks at what's shipping next

<p>
  <a href="https://discord.gg/RZq9NT62nc"><img alt="Join the Traceway Community on Discord" src="https://img.shields.io/badge/Join%20the%20Community-on%20Discord-5865F2?style=for-the-badge&logo=discord&logoColor=white" /></a>
</p>

## Contribute

Contributions are welcome. Pull requests get reviewed and merged. If you're not sure where to start or want to discuss an idea first, [open an issue](https://github.com/tracewayapp/traceway/issues) or drop by the [community Discord](https://discord.gg/RZq9NT62nc) and we'll talk it through.

## Links

- [Website](https://tracewayapp.com)
- [Documentation](https://docs.tracewayapp.com/client)
- [Traceway Cloud](https://cloud.tracewayapp.com): managed hosting (same MIT code, run by us)
- [Community Discord](https://discord.gg/RZq9NT62nc): chat with the team and other users
