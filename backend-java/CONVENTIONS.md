# Java backend conventions

The Java server is a port of the Go backend in `backend/` on Spring Boot. **Go is the reference** for what a client can see:
paths, status codes, messages, JSON and stored formats. How it is built is Spring's way, not Go's. `AGENTS.md` at the repo root
describes the product.

```sh
cd backend-java
MAVEN_OPTS=-Xmx1g mise exec -- mvn -q package          # unit tests + bin/traceway-java{,-duckdb,-pgch}
SKIP_BUILD=1 ./check.sh logs contract.Contract.test_log_query          # acceptance suites of backend-rust/tests
STORAGE=pgch SKIP_BUILD=1 ./check.sh accounts.Accounts.test_project    # with a disposable PostgreSQL and ClickHouse
```

## Layers

```
com.tracewayapp.traceway
  controllers/     HTTP: paths, credentials, DTO in, DTO out. No SQL, no rules.
  dto/<area>/      what the API reads and writes: XRequest, XResponse
  services/<area>/ the rules of the product, transactions, background workers
  repositories/    SQL: transactional/ (main database), telemetry/ (interfaces; embedded/ for SQLite and DuckDB, clickhouse/)
  models/<area>/   rows and values the services and repositories work with
  security/        who is calling: credentials, roles, agent scopes
  web/             what all endpoints share: filters, limits, JSON, error answers, Jetty
  validation/      constraints of requests
  error/           ApiException, the refusal a client is told about
  query/ mcp/ ...  PromQL, LogQL and TraceQL engines; the MCP server
  db/ config/ monitoring/ json/ util/ storage/
```

A layer uses the ones below it, never one above: a repository knows no service, a service no controller and no servlet type, a
model neither. `services/slo`, `controllers/SloController` and `dto/slo` are the example to copy.

## Controllers

```java
/** Service level objectives of a project. */
@RestController
@RequestMapping("/api/slos")
@ProjectAccess
class SloController {
    private final SloService sloService;

    SloController(SloService sloService) {
        this.sloService = sloService;
    }

    @PostMapping
    @ProjectAccess(write = true)
    @ResponseStatus(HttpStatus.CREATED)
    SloResponse create(@CurrentProject UUID projectId, @CurrentUser int userId, @Valid @RequestBody SloRequest request) {
        return SloResponse.of(sloService.create(projectId, userId, request));
    }

    @GetMapping("/{id}")
    SloDetailResponse get(@CurrentProject UUID projectId, @PathId("SLO id") int id) { ... }
}
```

- The class is package-private and has one service, or a few. A method maps arguments to one service call and its result to a
  response. More than that belongs in the service.
- **Every endpoint names its credential**, on the method or the class (the method wins); `WiringTest` fails without one, and a
  request to such an endpoint is refused: `@Anyone`, `@SignedIn`, `@ProjectAccess(write)`, `@OrganizationAccess(admin)`,
  `@IngestToken`, `@UploadToken`, `@SetupToken`, `@RunnerSecret`, `@HealthToken`.
- What the credential tells is a parameter: `@CurrentUser int` or `BearerIdentity`, `@CurrentProject UUID` or `Project`,
  `@CurrentOrganization int`. Others: `@PathId("what it is called") int|UUID` (400 `Invalid <what>`), `@ClientAddress String`,
  `@InstanceAddress String` (where SDKs and the CLI reach this server), `ClientConnection` (`isGone()`), `@RequestParam`,
  `UploadBody`, `@TimeParam Instant` (null for a time that is missing or none), `@OptionalBody XRequest` (never null: a body that
  cannot be read counts as `{}`), and `DeferredBody<T>` in place of `@Valid @RequestBody` where a missing row must answer 404
  before a body that cannot be read answers 400.
- Limits: `@RateLimited(calls = 10)` per minute and address (or `by = USER`), `@MaxBody` (8 MB unless it says otherwise),
  `@Admission` for ingest.
- `@AgentAccess(write)` opens an endpoint to agent credentials (personal access tokens, the CLI, MCP). `AgentAccessTest` compares
  them with the allowlist of the Go server.
- A handler that answers something other than JSON returns `ResponseEntity<byte[]>` with its content type; a stream is written to
  `HttpServletResponse`.

## DTOs

Records in `dto/<area>`, one per file, `XRequest` and `XResponse`. A row of a table is never answered as it is: `SloResponse.of(slo)`
says what the API shows, and the model stays free of JSON annotations. A value that a read computes only to be shown (`SliBucket`)
may be part of a response. No `Map` for an object whose fields are known.

- The components are in the order of the JSON, which is Go's: the fields of its struct, or sorted by name where Go answers a
  `gin.H`. Some tools compare text.
- `@Nullable` (JSpecify) marks what may be null. In a request, numbers that are absent or null are 0, boxed types and lists are
  null, and a `String` is `""`. `@KeepNull` leaves a `String` null, for a request that tells "not mentioned" from "emptied".
  In a response null is written as `null`; `@OmitEmpty` leaves out null, `""`, 0, false and empty. A list of telemetry without rows
  is `[]` on every storage; elsewhere keep null and `[]` apart as Go does.
- Times are `Instant`; `@JsonProperty("snake_name")` only where the API has such names. Unknown fields are ignored.
- What several requests share is a record they hold `@JsonUnwrapped`, with `@Valid` when it has constraints: `Period` for
  `fromDate` and `toDate`, `ListRequest` for a list of telemetry with its search, order and page.
- `RawJson` is a document kept as it was sent. `ComparedJson.text` writes JSON that something compares as text (a tag map in
  SQLite, a list searched with `LIKE`).

### Validation

Constraints are on the components. One **with a message** is a rule of the product: 422 and that message. One without is about the
shape of the request: 400. Those about the shape are answered first, then the others in the order of the fields.

```java
public record SloRequest(
        @NotEmpty(message = "Name is required.")
        @MaxBytes(value = 200, message = "Name must be 200 characters or fewer.")
        String name, ...) {
    public SloRequest {
        name = Strings.trimSpace(name);
    }
}
```

`jakarta.validation.constraints` has most, `validation/` has `@MaxBytes` (Go counts bytes) and `@OneOf`. The controller checks them
with `@Valid`. Where a 404 has to win, as in an update, the service calls `requestValidator.check(request)` after its lookup. A rule
that needs the database or several fields is code in the service.

## Services

`@Service` classes with constructor injection and final fields; `services/<area>`. They take ids, request DTOs and values, and
return models or, where the result is made for one endpoint, its response DTO.

- **A refusal is an exception**: `ApiException.notFound(message)`, `badRequest`, `forbidden`, `conflict`, `invalid` (422),
  `empty(status)`, or `new ApiException(504, message)`. It rolls back, and `web/error/ApiExceptionHandler` answers it.
- **Everything else goes up as it is.** The handler logs it with the route, reports it as an issue and answers an empty 500. Do not
  catch an exception to add "failed to ..." to it: the stack trace says where it was. `Log.error("what failed", e)` reports an error
  the request survives.
- `@Transactional` on each method that writes, and on one that has to read several rows of the main database as of one moment. A
  single read needs none. It rolls back on every exception, checked ones too. The main SQLite database has **one connection**:
  nothing slow belongs in a transaction, so no telemetry read, no HTTP call and no hashing of passwords.
- Spring applies `@Transactional` to calls from other classes only. For a part of a method, `db.transaction(() -> ...)` does the same
  in place, and joins a transaction that is open.
- `AfterCommit.run(...)` for what others may only see once it is saved: waking a worker, refreshing a cache, deleting telemetry.

## Repositories

- **Main database**: one `@Repository` class per aggregate on Spring's `JdbcClient`, for SQLite and PostgreSQL alike. No interface.
- **Telemetry**: an interface with `EmbeddedXxx` (`@EmbeddedStorage`; SQLite and DuckDB) and `ClickHouseXxx` (`@ClickHouseStorage`).
  What SQLite and DuckDB spell differently is in `EmbeddedDialect`; rows are written through `RowWriter`.
- Named parameters: `jdbc.sql("... WHERE id = :id").param("id", id).query(Slo.class).optional()`. Rows map to records by constructor,
  `created_at` to `createdAt`; `Instant`, `UUID`, `RawJson`, `List<String>` and `Map<String, String>` are converted both ways, in the
  formats the Go server reads (`db/ColumnValues`). `optional()` fails on more than one row. The client refuses
  `stream()`, which would keep SQLite's only connection until it is closed: use `.list().stream()`. Lists are never null.
- `RETURNING id` for a new id. A unique index that refuses a row throws `DuplicateKeyException`.
- Migrations are the Go files, packaged from `backend/app/migrations`. Schema changes go into the Go tree first.

## Workers and wiring

A worker extends or holds `lifecycle/BackgroundWork` and is a `SmartLifecycle` bean: it starts after the databases are migrated and
the caches loaded, and has until `ShutdownClock` ends to finish. `services/ops/Periodic` runs work at an interval,
`services/retention/PruneWorker` deletes old rows of the main database once a day. Wrap each tick in `Monitoring.runTask`.

Beans are found by their stereotypes. `@EmbeddedStorage` and `@ClickHouseStorage` decide which exist for a storage, and `WiringTest`
checks that each of the three has all it needs. Static are only pure functions and what belongs to the process: `Monitoring`, `Log`.

## Monitoring

Package `monitoring`: the server reporting itself over OpenTelemetry. All of
it is a no-op until `MONITORING_TRACEWAY_URL` is set, so call it unconditionally. What Go's calls became:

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
| `monitoring.RecordIngestBatch` and the other ingest counters | an injected `IngestMetrics`: `stored(...)`, `logsReceived`, `planLimited`, ... |
| `config.Logf`, `config.LogEvent(ctx, fields, ...)` | `Log.info`, `Log.warn`, `Log.failure` (no issue comes of it), `Log.event(fields, format, args...)` |
| `config.LogfLocal` | `Log.local`: never leaves the machine, for lines with a secret in them |

The current request or task is the one of the running thread, so nothing takes a ctx. Work started on another thread
loses it unless wrapped: `executor.submit(Monitoring.inherit(() -> ...))`. Request spans, uncaught exceptions and database statements
are recorded without any call.

## Config

`Config` is what the environment sets, read once at the start: a record per topic (`config.smtp().host()`), with the defaults
applied and every value of the type it is used as. `.env` fills in what the environment does not set. The launcher chooses the
databases (`-Dtraceway.storage=sqlite|duckdb|pgch`), never code.

It is not bound with `@ConfigurationProperties`: the names are those of `dev-docs/environment.md`, and a value that makes no sense
has to become its default, where Spring would refuse to start. A new variable is read in the record of its topic, through `Variables`,
and goes into Go's `config.go` and `dev-docs/environment.md` first.

What Spring itself is set to is in `application.properties`, and the log format in `logback-spring.xml`.

## Style

Names say what a thing is in Java, not what it was called in Go. A comment says why, not what: no "port of", no names of Go
functions, no history. Constants instead of repeated literals. Lines of at most 130 characters. No fully qualified names in code.

## Tests

`Parts.of(db)` makes any bean for a test with the server's own wiring, `@Transactional` included: `parts.get(SloService.class)`, and
`parts.with(ObjectStore.class, fake)` puts in one of the test's own. `TelemetryDatabase` brings fresh databases, and
`@OnEmbeddedStores` runs a test on SQLite and DuckDB; `@OnTelemetryStores` adds ClickHouse when `TEST_CLICKHOUSE_URL` names a
disposable server. `TestServer` has an organization with two members and a project in them.

What a client sees is proven by the acceptance suites in `backend-rust/tests`, which run the packaged server. Run the ones of your
area, on all three storages when SQL changed. Differences that are meant are in [README.md](README.md#known-differences).
