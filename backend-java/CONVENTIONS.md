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
  Main                 startup order of cmd/run.go
  app/                 Module, Modules (the one list of modules), CoreModule (static files, /health, /version),
                       Bootstrap (BOOTSTRAP_FILE), StatusDomains, Stub
  http/                Jetty server, Router (gin semantics), Ctx (gin.Context), RequestBody, binding/
  json/                GoJson (encoding/json + gin), @OmitEmpty, @Nullable
  monitoring/          self-monitoring: Monitoring (the API every domain calls), request and statement spans, reporters
  config/              Config (every env var of config.Cfg), Env (.env), Log, Storage
  db/                  Db (the db package), Database (JDBI per database), Connections, Migrations, ClickHouse,
                       Repositories (registry), SqlTimes, PgNotify
  auth/                Jwt, Passwords, AppAuth, AgentGate, AgentRoutes, Access, ServiceAuth, AuthContext
  middleware/          Transactional, Bodies, RateLimit, Cors, SecurityHeaders, ApiErrors, ForwardedForWarning
  email/               EmailService (SendEmail), GoTemplate (the .gohtml templates, shared with Go)
  util/                Uuids, Pagination, GoTime
  accounts/ projects/  ported domains
  agentauth/ ingest/ telemetry/ queries/ dashboards/ alerting/ oncall/ monitors/ sdkconfig/ mcp/   to port
```

One package per domain. A domain owns its `*Module`, controllers, models, repositories and workers; it touches
another domain only through that domain's public classes or a hook (below). `PARITY.md` lists every Go controller
file, middleware and worker with its owning domain and status: update your rows when you port them.

## Routes

`routes.go` is already ported: every route is registered in its domain's `*Module.routes` with the exact Go middleware
chain, and `Stub.todo("Controller.Method")` stands in for each handler not ported yet. Porting a handler means
replacing the stub with a method reference; never change the path or the chain unless Go changes it.

```java
// telemetry/TelemetryModule.java
api.post("/logs", AppAuth.USE_APP_AUTH, Access.REQUIRE_PROJECT_ACCESS, LogController::list);

// telemetry/LogController.java
public static void list(Ctx c) throws Exception {
    LogQuery q;
    try {
        q = c.bindJson(LogQuery.class);                 // c.ShouldBindJSON
    } catch (Binder.BindException e) {
        Bodies.rejectBindError(c, e, "Invalid request body");   // 413/408 for body failures, else 400 + message
        return;
    }
    if (q.pagination().pageSize() > 500) {
        c.json(400, GoJson.error("pageSize must be at most 500"));
        return;
    }
    UUID projectId = AuthContext.projectId(c);          // set by RequireProjectAccess / UseClientAuth
    c.json(200, LogRecordRepository.get().list(projectId, q));
}
```

- `api` is the `/api` group, `root` the origin root. `api.match(List.of("POST", "OPTIONS"), path, ...)` is gin's
  `Match`. Global middleware (security headers, client IP warning) already runs for every request and for NoRoute.
- Router semantics are gin's: static segments beat `:param`, which beats `*catchall` (value starts with `/`);
  backtracking; trailing-slash redirect (301 GET, 307 otherwise, no global middleware); no 405, a method miss runs
  NoRoute; NoRoute with nothing written answers `404 page not found` (text/plain).
- Middleware constants: `AppAuth.USE_APP_AUTH`, `Access.REQUIRE_PROJECT_ACCESS|REQUIRE_WRITE_ACCESS|REQUIRE_ADMIN_ACCESS|REQUIRE_ORGANIZATION_ACCESS`,
  `Transactional.TRANSACTIONAL`, `Bodies.BUFFER_AUTH_BODY`, `RateLimit.perIp(n, window)` / `perUser` / `oauthTokenPerIp`
  (each call is its own budget, as each Go call is), `Cors.*`, `ServiceAuth.USE_CLIENT_AUTH|USE_SOURCE_MAP_AUTH`,
  `ApiErrors.*`. Placeholders to replace: `IngestMiddleware.*` (pass-through), `RunnerAuth`, `SetupAuth` (deny).
- A new agent-reachable route needs its entry in `auth/AgentRoutes.java` (generated from `agent_routes.go`; keep it in step).

## Ctx (gin.Context)

Request: `method() path() fullPath() param(n) query(n) query(n, def) queryOrNull(n) queryArray(n) header(n)
headerValues(n) contentType() host() clientIP() remoteIP() body() bodyStream() bindJson(T) limitBody(max)
guardBody(idle, total)`. Values: `set/get`, and `AuthContext.userId(c) / userEmail / identity / projectId / project /
organizationId / userOrgRole`.

Response (buffered until the chain ends): `json(code, v)` (HTML-escaped like `c.JSON`), `string`, `data(code, type,
bytes)`, `status`, `header(n, v)`, `responseHeaders()`, `redirect(code, url)` (Go's `http.Redirect`), `abort()`,
`abortWithStatus(code)` (status, empty body), `abortWithStatusJson`, `abortWithError(500, err)` (empty body, error
logged), `error(err)` (`c.Error`, non-fatal). Once written, the status is locked, as in gin. Streaming (SSE, long
downloads): `c.stream()` commits headers and returns an OutputStream; never under `Transactional`. Long-lived
handlers call `c.disableIdleTimeout()`.

Gzip, `Vary: Accept-Encoding`, Content-Length, unread-body draining (256 KB) and the body progress guard (30 s idle,
10 min total, 1 KB/s after 20 s) are done by the server, as gzhttp and net/http do.

## JSON

`GoJson.MAPPER` is the only ObjectMapper. Response bodies are records whose component order is the Go struct's
field order. Maps (and `GoJson.h("k", v, ...)`, gin's `gin.H`) serialize with sorted keys; use `GoJson.object()`
(an ObjectNode) when you need a map in insertion order.

| Go | Java |
|---|---|
| `json:"x,omitempty"` | `@OmitEmpty` on the component (null, "", 0, false, empty list/map omitted) |
| `[]T` nil / empty | `null` → `null`, `List.of()` → `[]` (keep Go's nil-vs-empty exactly) |
| `time.Time` | `Instant` (RFC 3339 nano, trailing zeros trimmed, `Z`) |
| `float64` | `double` (Go formatting: `1`, `0.5`, `1e+21`, `1e-7`; NaN/Inf fail like Go) |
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
- 4xx: `c.json(code, GoJson.error("message"))`; 422 for business validation, 400 for malformed requests.
- Body read failures: `Bodies.rejectBindError` (dashboard), `Bodies.rejectIngestBindError` (ingest: 503 + Retry-After 2).

## Transactions

- Routes with `Transactional.TRANSACTIONAL` get a main-database transaction: `Handle tx = Db.tx(c)`. It commits on a
  2xx/3xx answer, rolls back otherwise; a failed commit answers 500 with the original headers. Queue work for after
  the commit with `Db.onCommit(c, () -> ProjectCache.addProject(p))`.
- Elsewhere: `Db.transaction(tx -> repo.find(tx, id))` (`db.ExecuteTransaction`). Never call it inside a
  `Transactional` route: the SQLite main database has one connection, exactly as in Go.
- Telemetry stores have no transactions: `Db.telemetry().withHandle(h -> ...)` (SQLite/DuckDB) or `Db.clickhouse()`.

## Repositories

An interface per repository with a static `get()`, and implementations registered in the module's `init`:

```java
public interface SavedFilterRepository {
    static SavedFilterRepository get() { return Repositories.get(SavedFilterRepository.class); }
    List<SavedFilter> list(Handle tx, UUID projectId, String page);
}

// queries/QueriesModule.java
@Override public void init(App app) {
    Repositories.register(SavedFilterRepository.class, new SqlSavedFilterRepository());
}
```

- **Main database (SQLite and PostgreSQL)**: one `Sql*` implementation, as Go keeps its pg and sqlite copies
  byte-identical. Use JDBI named parameters (`:name`, same as lit); branch on `Db.mainDialect()` only where the SQL
  really differs (`pg_advisory_xact_lock`, `FOR UPDATE`). `Optional` for single rows (lit's nil), lists never null.
- **Telemetry**: `EmbeddedXxx` serves SQLite and DuckDB (`Db.telemetry()`), `ClickHouseXxx` serves ClickHouse
  (`Db.clickhouse()`); a module registers both by `Db.storage()`, and `RepositoryRegistrationTest` fails when a store has
  none. What the embedded stores spell differently belongs in `EmbeddedDialect`; rows are written through `RowWriter`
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
| `monitoring.RecordIngestBatch` and the other ingest counters | `ingest.IngestMetrics.get()`: `stored(...)`, `logsReceived`, `planLimited`, ... |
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

Unit tests under `src/test/java` for logic with Go-defined output (see `GoJsonTest`, `JwtTest`, `RouterTest`,
`MigrationsTest`). Behavior is proven with the harness: run the suite that covers your domain and compare with the Go
binary when a result is unclear. Known differences that are not bugs to fix: zstd response compression is not offered
(gzip only), and no embedded API.
