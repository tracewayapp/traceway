# Java backend conventions

The Java server is a port of the Go backend in `backend/`. **Go is the reference**: port behavior exactly (status
codes, messages, JSON field order, nil-vs-empty lists, stored formats). `backend-rust/` is a second reference; where
it differs from Go, Go wins. `AGENTS.md` at the repo root describes the product.

Build and run:

```sh
cd backend-java
MAVEN_OPTS=-Xmx1g mise exec -- mvn -q package          # unit tests + bin/traceway-java{,-duckdb,-pgch}
./check.sh                                              # build, then the foundation harness suites
SKIP_BUILD=1 ./check.sh logs contract.Contract.test_log_query
STORAGE=pgch SKIP_BUILD=1 ./check.sh accounts.Accounts.test_project   # disposable PostgreSQL + ClickHouse
```

The harness is `backend-rust/tests` (never copy it): `SERVER=$PWD/bin/traceway-java python3 ../backend-rust/tests/<suite>.py`.
To see what Go does, build it once: `(cd ../backend && go build -o <scratch>/traceway ./cmd/traceway)` and run the
same suite with `SERVER=<scratch>/traceway`. Run one suite at a time (memory is tight) and stop servers you start.

## Layout

```
com.tracewayapp.traceway
  Main                 the standalone server
  ext/                 the public API: extensions, and the server inside another application
  app/                 EmbeddedServer and ClickHouseServer (the two Dagger components), Server (startup order of cmd/run.go), Module,
                       Modules (their order), CoreModule (static files, /health, /version), Bootstrap (BOOTSTRAP_FILE), Seed
  http/                Jetty server, Router (gin semantics), Ctx (gin.Context), HttpException, RequestBody, binding/
  json/                Json, ComparedJson (text that is compared), RawJson (a value kept as its text), @OmitEmpty, @Nullable
  monitoring/          self-monitoring: Monitoring (the API every domain calls), request and statement spans, reporters
  config/              Config (every env var of config.Cfg), Env (.env), Log, Storage
  db/                  Db (the db package), Database (JDBI per database), Connections, Migrations, ClickHouse,
                       SqlTimes, PgNotify
  auth/                Jwt, Passwords, AppAuth, AgentGate, AgentRoutes, Access, ServiceAuth, AuthContext
  middleware/          Transactional, Bodies, RateLimit, Cors, SecurityHeaders, ApiErrors, ForwardedForWarning
  email/               EmailService (SendEmail), GoTemplate (the .gohtml templates, shared with Go)
  util/                Uuids, Pagination; Go* where a result has to equal Go's (number text, math, quoting)
  accounts/ projects/  ported domains
  agentauth/ ingest/ telemetry/ queries/ dashboards/ alerting/ oncall/ monitors/ slo/ sdkconfig/ symbolication/ mcp/ ops/
```

One package per domain. A domain owns its `*Module`, `*Bindings`, controllers, models, repositories and workers; it touches
another domain only through that domain's public classes or a hook (below). `PARITY.md` lists every Go controller
file, middleware and worker with its owning domain and status: update your rows when you port them.

## Routes

Every route of `routes.go` is registered in its domain's `*Module.routes` with the exact Go middleware chain. Never
change a path or a chain unless Go changes it.

```java
// dashboards/DashboardsModule.java
api.get("/saved-filters", appAuth::authenticate, access::requireProject, transactional::handle, savedFilterController::list);

// metrics/SavedFilterController.java
@Inject
SavedFilterController(SavedFilterRepository savedFilterRepository) {
    this.savedFilterRepository = savedFilterRepository;
}

public void create(Ctx c) {
    CreateRequest req = Bodies.bind(c, CreateRequest.class, "Invalid request body");   // 413/408 for body failures, else 400 + message
    requirePage(req.page, 422);                                                        // throws HttpException
    UUID projectId = AuthContext.projectId(c);          // set by requireProject / requireIngestToken
    ...
    c.json(201, saved);
}
```

- `api` is the `/api` group, `root` the origin root. `api.match(List.of("POST", "OPTIONS"), path, ...)` is gin's
  `Match`. Global middleware (security headers, client IP warning) already runs for every request and for NoRoute.
- Router semantics are gin's: static segments beat `:param`, which beats `*catchall` (value starts with `/`);
  backtracking; trailing-slash redirect (301 GET, 307 otherwise, no global middleware); no 405, a method miss runs
  NoRoute; NoRoute with nothing written answers `404 page not found` (text/plain).
- Middleware: `appAuth::authenticate`, `access::requireProject|requireWrite|requireAdmin|requireOrganization`,
  `transactional::handle`, `serviceAuth::requireIngestToken|requireUploadToken`, `Bodies.BUFFER_AUTH_BODY`,
  `RateLimit.perIp(n, window)` / `perUser` / `oauthTokenPerIp` (each call is its own budget, as each Go call is), `Cors.*`,
  `ApiErrors.*`.
- A new agent-reachable route needs its entry in `auth/AgentRoutes.java` (generated from `agent_routes.go`; keep it in step).

## Ctx (gin.Context)

Request: `method() path() fullPath() param(n) query(n) query(n, def) queryOrNull(n) queryArray(n) header(n)
headerValues(n) contentType() host() clientIP() remoteIP() body() bodyStream() bindJson(T) limitBody(max)
guardBody(idle, total)`. Values: `set/get`, and `AuthContext.userId(c) / userEmail / identity / projectId / project /
organizationId / userOrgRole`.

Response (buffered until the chain ends): `json(code, v)`, `string`, `data(code, type,
bytes)`, `status`, `header(n, v)`, `responseHeaders()`, `redirect(code, url)` (Go's `http.Redirect`), `abort()`,
`abortWithStatus(code)` (status, empty body), `abortWithStatusJson`, `abortWithError(500, err)` (empty body, error
logged), `error(err)` (`c.Error`, non-fatal). Once written, the status is locked, as in gin. Streaming (SSE, long
downloads): `c.stream()` commits headers and returns an OutputStream; never under `Transactional`. Long-lived
handlers call `c.disableIdleTimeout()`.

Gzip, `Vary: Accept-Encoding`, Content-Length, unread-body draining (256 KB) and the body progress guard (30 s idle,
10 min total, 1 KB/s after 20 s) are done by the server, as gzhttp and net/http do.

## JSON

`Json.MAPPER` is the only ObjectMapper. Response bodies are records whose component order is the Go struct's field order.
Maps (and `Json.h("k", v, ...)`, gin's `gin.H`) serialize with sorted keys; use `Json.object()` (an ObjectNode) when you
need a map in insertion order. The text is Jackson's, not Go's: `<` is not escaped, and a number may read `1.0E-7`. What a client can
tell apart is kept: null and `[]`, fields that are left out, and whole numbers, which are written without a fraction
because Go, Swift and Kotlin clients read them into integers.

`ComparedJson.text(value)` is for JSON that something compares as text: a list in an attribute, a log body, the tags of a metric
in SQLite or DuckDB (`GROUP BY tags`), a text list searched with `LIKE`, the bytes under a hash. It writes what Go's `json.Marshal`
does, since rules, filters and rows written by the Go server hold that text.

| Go | Java |
|---|---|
| `json:"x,omitempty"` | `@OmitEmpty` on the component (null, "", 0, false, empty list/map omitted) |
| `[]T` nil / empty | `null` → `null`, `List.of()` → `[]` (keep Go's nil-vs-empty exactly) |
| `time.Time` | `Instant` (RFC 3339 nano, trailing zeros trimmed, `Z`) |
| `float64` | `double` (a whole number without a fraction; NaN and infinity fail) |
| request `string` | `String` — absent/null decodes to `""` |
| request `*string` | `@Nullable String` |
| request `*int`, `*bool`, `*[]T` | `Integer`, `Boolean`, `List<T>` (null = absent) |
| `json:"snake_name"` | `@JsonProperty("snake_name")` |

Decoding is Go's: unknown fields ignored, names case-insensitive, no string→number coercion. `c.bindJson` is
`ShouldBindJSON` (first JSON value only, then validation): annotate components with `@Required`, `@Email`, `@Min(n)`,
`@Max(n)`, `@OneOf({...})` from `http.binding`; the error text is go-playground's
(`Key: 'RegisterRequest.Password' Error:Field validation for 'Password' failed on the 'min' tag`), so name request
records like the Go structs when a handler echoes `err.Error()`.

## Errors

- 500: `c.abortWithError(500, new IllegalStateException("what failed: " + e.getMessage(), e))`. An uncaught exception
  in a handler is gin.Recovery: 500 with an empty body (and rollback under `Transactional`).
- 4xx: throw it, from the handler or anything it calls: `HttpException.badRequest(message)`, `forbidden`, `notFound`,
  `conflict`, `invalid` (422, business validation), `empty(status)` without a body, or `new HttpException(status, message, body)`.
  The server answers it in one place, and a `Transactional` route rolls back. Do not answer and return: a caller could go on.
- Body read failures: `Bodies.bind` throws the right answer (dashboard); `Bodies.rejectIngestBindError` (ingest: 503 + Retry-After 2).

## Transactions

- Routes with `transactional::handle` get a main-database transaction: `Handle tx = Db.tx(c)`. It commits on a
  2xx/3xx answer, rolls back otherwise; a failed commit answers 500 with the original headers. Queue work for after
  the commit with `Db.onCommit(c, () -> projectCache.addProject(p))`.
- Elsewhere: `db.transaction(tx -> repo.find(tx, id))` (`db.ExecuteTransaction`). Never call it inside a
  `Transactional` route: the SQLite main database has one connection, exactly as in Go.
- Telemetry stores have no transactions: `db.telemetry().withHandle(h -> ...)` (SQLite/DuckDB) or `db.clickhouse()`.

## Wiring

[Dagger](https://dagger.dev) builds the server at compile time: a missing binding or a cycle fails the build. A class takes what it
needs in an `@Inject` constructor and keeps it in final fields; one that holds state is a `@Singleton`. An interface names its
implementation in the `*Bindings` of its domain:

```java
@dagger.Module
public abstract class DashboardsBindings {
    @Binds
    abstract SavedFilterRepository savedFilterRepository(SqlSavedFilterRepository implementation);
}
```

`Embedded*Bindings` are in `EmbeddedServer` (SQLite and DuckDB), `ClickHouse*Bindings` in `ClickHouseServer`, and the others in both.
A new domain adds its bindings to both components and its module to `Modules`. Static are only pure functions and what belongs
to the process rather than to a server: `Monitoring`, `Log`, `RateLimit`, `Bodies`.

## Repositories

- **Main database (SQLite and PostgreSQL)**: one `Sql*` implementation, as Go keeps its pg and sqlite copies
  byte-identical. Use JDBI named parameters (`:name`, same as lit); branch on `db.mainDialect()` only where the SQL
  really differs (`pg_advisory_xact_lock`, `FOR UPDATE`). `Optional` for single rows (lit's nil), lists never null.
- **Telemetry**: `EmbeddedXxx` serves SQLite and DuckDB (`db.telemetry()`), `ClickHouseXxx` serves ClickHouse
  (`db.clickhouse()`); each is bound in its component, and the build fails when a store has none. What the embedded stores spell differently belongs in `EmbeddedDialect`; rows are written through `RowWriter`
  (statements on SQLite, an Appender that skips and counts refused rows on DuckDB), upserts through
  `EmbeddedInserts.run`. Annotate a test with `@OnEmbeddedStores` to run it on both.
- Rows map to records by constructor (`created_at` fills `createdAt`); every component needs a column. Columns typed
  `Instant`, `UUID`, `List<String>` (JSON text, Go `StringSlice`) and `Map<String,String>` map automatically.
- Stored formats must stay readable by the Go server: an `Instant` argument is written as Go's `time.Time.String()`
  on the SQLite main database (`2026-12-23 21:07:21.6 +0000 UTC`), as `2006-01-02T15:04:05.000000000Z` on SQLite
  telemetry, natively on PostgreSQL/DuckDB. Auth-token tables bind `AuthTokens.formatTime(t)` text like Go. A
  `StringSlice` column is written with `Database.stringListValue(list)` (`"[]"` for nil). `SqlTimes.parse` reads all
  of them. UUIDs are lowercase text on SQLite.
- Migrations are the Go files, packaged from `backend/app/migrations`; never add SQL files here. Schema changes go
  into the Go tree first.

## Hooks between domains

`ProjectHooks` (after insert, populate dashboards, before delete, project limit), `AccountHooks` (post-registration,
member removed, member/organization limits), `StatusDomains.install` (custom status-page hosts). Register them in
`Module.init`. Add a hook when Go calls across packages; do not import another domain's internals.

## Workers

Start background work in `Module.start(app)` (databases migrated, caches loaded) on virtual threads or a
`ScheduledExecutorService` with virtual threads; stop it in `Module.stop(app)`. Poll intervals come from `Config`
(`Config.pollSeconds(cfg.outboxPollSeconds, 5)`). Startup backfills that Go runs right after migrations go in
`Module.migrated(app)`. Log with `Log.logf` (`Log.local` for lines carrying a secret). Wrap each tick in
`Monitoring.runTask` (below).

`ops.Periodic.start(name, interval, work)` runs work now and then at an interval; `ops.retention.PruneWorker` is the
daily delete of old main-database rows. On SIGTERM `ops.lifecycle.Termination` calls every `Module.stop` at the same
time, while HTTP requests are still answered: a stop must not rely on another module's having ended, and should finish
within `app.shutdownTimeLeft()`.

## Monitoring

Package `monitoring` is Go's `app/traceway` + `app/monitoring`: the server reporting itself over OpenTelemetry. All of
it is a no-op until `MONITORING_TRACEWAY_URL` is set, so call it unconditionally. Port every Go call site:

| Go | Java |
|---|---|
| `traceway.RunTask(ctx, "outbox.drain", fn)` | `Monitoring.runTask("outbox.drain", () -> drain())` (rethrows what it throws, already reported) |
| `traceway.SkipTask(ctx)` | `Monitoring.skipTask()` |
| `traceway.CaptureException(fmt.Errorf("x: %w", err))` | `Log.error("x", e)` (stdout and an issue) or `Monitoring.captureException("x", e)` (issue only) |
| `traceway.CaptureExceptionContext(ctx, err)` | `Log.errorOnSpan("x", e)` or `Monitoring.captureOnSpan("x", e)`: marks the current task or request failed |
| `traceway.CaptureMessage(text)` | `Monitoring.captureMessage(text)` |
| `ctx, span := traceway.StartSpan(ctx, "loading x"); defer span.End()` | `try (var _ = Monitoring.startSpan("loading x")) { ... }` |
| `traceway.SetAttribute(ctx, k, v)` | `Monitoring.setAttribute(k, v)` (or `.set(k, v)` on a started span) |
| `traceway.CaptureMetric`, `CaptureMetricWithTags` | `Monitoring.metric(name, value[, tags])` |
| `traceway.CaptureMetricMax`, `CaptureCount` | `Monitoring.metricMax`, `Monitoring.count` |
| `monitoring.RecordIngestBatch` and the other ingest counters | an injected `ingest.IngestMetrics`: `stored(...)`, `logsReceived`, `planLimited`, ... |
| `config.LogEvent(ctx, fields, ...)` | `Log.event(fields, format, args...)` |

The current request or task is the one of the running thread, so nothing takes a ctx. Work started on another thread
loses it unless wrapped: `executor.submit(Monitoring.inherit(() -> ...))`. Request spans, errors given to
`c.error`/`c.abortWithError`, uncaught exceptions and database statements are recorded without any call.

## Config

`Config` has every variable of `config.Cfg` as the raw string Go keeps (`cfg.smtpEnabled.equals("true")`), plus the
helpers (`trustedProxyList()`, `publicBaseUrlOrDev()`, `sizeMB`, `pollSeconds`). `.env` is loaded like
`godotenv.Load()` (the environment wins). The storage combination comes from the launcher
(`-Dtraceway.storage=sqlite|duckdb|pgch`), never from code. New variables: add them to Go's `config.go` and
`dev-docs/environment.md` first.

## Tests

`Parts.of(db)` wires the server's classes for a test: `parts.get(LogController.class)`, and `parts.with(ObjectStore.class, fake)` to put
in one of the test's own, before anything uses it. `TestServer` runs all of it behind HTTP.

Unit tests under `src/test/java` for logic with Go-defined output (see `JsonTest`, `JwtTest`, `RouterTest`,
`MigrationsTest`). Behavior is proven with the harness: run the suite that covers your domain and compare with the Go
binary when a result is unclear. Differences that are not bugs to fix are in [README.md](README.md#known-differences).
