# Traceway in Java (experimental)

An implementation of the Traceway backend and the Playwright runner in Java 25. It serves the same HTTP API and dashboard as the Go backend, reads the same environment variables and works on the same databases, so a deployment can be moved to it and back.

**It is experimental.** The Go backend in [`../backend`](../backend) is the product and the reference: features and fixes go there first, and where the two differ, Go is right. Keep a backup of the databases, and read [the known differences](#known-differences) first.

The server uses Jetty, JDBI and Jackson, wired by Dagger at compile time, and no framework. [CONVENTIONS.md](CONVENTIONS.md) says how the code is laid out, and [PARITY.md](PARITY.md) names the class for every Go controller, middleware and worker.

## Build and run

You need JDK 25 and Maven, or [mise](https://mise.jdx.dev), which installs both. The jar packages the migrations, the email templates and the prebuilt dashboard from the Go tree next to this directory.

```sh
cd backend-java
mvn package                      # compiles, runs the unit tests, writes target/traceway-java.jar and bin/

export JWT_SECRET=$(openssl rand -hex 32) PORTS=8082 SQLITE_PATH=/tmp/trial/traceway.db
mkdir -p /tmp/trial && bin/traceway-java
```

Open http://localhost:8082. Keep the secret: a new one signs everybody out. All variables are in [the environment reference](../dev-docs/environment.md).

`mvn package` writes one launcher per storage combination, which Go chooses with build tags:

| Launcher | Main database | Telemetry |
|---|---|---|
| `bin/traceway-java` | SQLite | SQLite |
| `bin/traceway-java-duckdb` | SQLite | DuckDB |
| `bin/traceway-java-pgch` | PostgreSQL | ClickHouse, over its HTTP port |
| `bin/traceway-java-runner` | | runs browser monitors for another server |

All start the same jar. Without a launcher, name the storage with `-Dtraceway.storage=sqlite|duckdb|pgch` or `TRACEWAY_STORAGE`. ClickHouse's HTTP address is derived from `CLICKHOUSE_SERVER` and `CLICKHOUSE_TLS`; `CLICKHOUSE_HTTP_URL` overrides it. `TRACEWAY_JAVA_OPTS` replaces the JVM options, `-Xmx512m -XX:+UseSerialGC`. The heap limit does not cover DuckDB, which `DUCKDB_MEMORY_LIMIT` does.

## Docker image

No image is published. Build it from the repository's root, where `STORAGE` is `sqlite`, `duckdb` or `pgch`:

```sh
docker build -f Dockerfile.java-experimental --build-arg STORAGE=duckdb -t traceway-java-experimental:duckdb .
python3 backend-rust/tests/image.py traceway-java-experimental:duckdb duckdb

docker run -d -p 8082:8082 -v traceway-java:/data -e JWT_SECRET="$(openssl rand -hex 32)" traceway-java-experimental:duckdb
```

The second command starts the image as a user would and checks sign-up, ingest, reads, the dashboard and a restart. `/data` holds the databases and stored files; the `pgch` image keeps files in `/app/storage`. The server runs as user 10001, unlike the Go image, so a volume the Go image used needs `chown -R 10001:10001` once.

Give the `duckdb` image at least 2 GB of memory and set `DUCKDB_MEMORY_LIMIT` to about half of it. The Java heap (512 MB by default, `TRACEWAY_JAVA_OPTS`) comes on top of DuckDB's own memory: in a 1 GB container with a 500 MB limit, uploads of 4,096 log records got the server killed for memory.

## Tests

`mvn package` runs the unit tests. Behavior is checked from outside, with the suites in [`../backend-rust/tests`](../backend-rust/tests) that also run against Go:

```sh
SERVER=$PWD/bin/traceway-java python3 ../backend-rust/tests/accounts.py
./check.sh logs contract.Contract.test_log_query                     # builds first; SKIP_BUILD=1 does not
STORAGE=pgch ./check.sh accounts.Accounts.test_project               # on disposable PostgreSQL and ClickHouse servers
```

Suites that compare two servers also need `REFERENCE`, a Go binary built from `../backend`.

## Extensions

The package `com.tracewayapp.traceway.ext` lets an application add to the server in the same process. [`ExampleApplication`](src/test/java/example/ExampleApplication.java) uses every hook:

```java
public static void main(String[] args) throws Exception {
    Traceway.standalone(server -> server
            .routes((api, parts) -> api.get("/billing", parts.auth()::authenticate, c -> c.json(200, plan(c))))
            .projectLimit((tx, organization) -> { if (full(tx, organization)) throw Limit.exceeded("Your plan includes 2 projects."); })
            .onReport(usage::add)
            .onShutdown(timeLeft -> usage.save()));
}
```

| Hook | Go | |
|---|---|---|
| `routes` | `ExtensionRoutes` | under `/api`; `ExtensionPoints` has the server's own middleware, database and services |
| `ingestPermission` | `IngestPermission` | what an organization's uploads may still store |
| `projectLimit`, `memberLimit`, `monitorLimit`, `organizationLimit` | the limit hooks | in the transaction that creates one more |
| `onReport`, `onAlert` | report and alert hooks | alert hooks run in a savepoint of the alert's transaction |
| `afterRegistration`, `afterRegistrationRequest` | `PostRegistrationHooks`, `PostRegistrationRequestHooks` | the second gets the request |
| `postgresMigrations` | `ExtensionPostgresMigrations` | with a ledger of its own, in steps or atomic |
| `emailTemplate` | `RegisterEmailTemplates` | |
| `afterStartup`, `onShutdown` | `PostStartupHooks`, `ShutdownHooks` | |
| `ingestSlotsPerCpu`, `asyncInserts` | `IngestSlotsPerCPU`, `AsyncInsertDefault`, `AsyncInsertPoolSize` | defaults that the environment overrides |

`Traceway.embedded()` is Go's `Run` with options: a server with SQLite or DuckDB for the telemetry of an application that has a purpose of its own ([`HostApplication`](src/test/java/example/HostApplication.java)). It never reads `JWT_SECRET` or a database address from the environment, which belongs to that application, and leaves its signals alone. A process can start one server.

Not offered: Go's `KeepPostgresRollback`, which holds one migration back for a pair of Go releases.

## Known differences

Found by comparing answers with Go's, and left on purpose.

**Errors**

- Issues the server reports about itself carry Java's error types and frames, not Go's (`self_monitoring.test_errors_carry_frames`).
- On SQLite and DuckDB the trace of a log list has no `logs.decode_rows` span: attributes go from the database to the answer as text, so there is no such step (`self_monitoring.ChildSpans.test_handlers`).
- Lists answer an empty page for a page number near 2^62, where Go's offset overflows and it answers 500.
- `POST /api/stats` on ClickHouse answers 0 for a metric without points, where Go answers an empty body; a post-mortem created on PostgreSQL has a time rounded to microseconds, like the row. Both are Go bugs.

**Embedding.** A setting that an embedded server refuses is an exception, where Go ends the process.

**HTTP.** Jetty parses the requests, and the following would need a parser of our own. No browser, SDK or proxy sends any of it. `backend-rust/tests/http1.py` fails for the first two, in `test_target_forms` and `test_connections`; its other tests pass.

| Request | Go | Java |
|---|---|---|
| a raw byte in the target that is not UTF-8 | kept | becomes U+FFFD, since Jetty decodes the target as UTF-8 |
| `PRI * HTTP/2.0`, how a client opens HTTP/2 without asking | the dashboard | 505 |
| `HTTP/1.2` and other minor versions | served | 505 |
| `CONNECT` | the dashboard | 400 |
| `Host: a,b` | served | 400 |
| `Transfer-Encoding` with HTTP/1.0 | ignored | 501, or it is read |
| `Connection: keep-alive, close` with HTTP/1.0 | stays open | closes |
| a chunk size followed by a space | accepted | 400 |
| more bytes after a body than its length, that are not a request | answered with 400 | the connection closes sooner |
