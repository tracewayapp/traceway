# Traceway in Java (experimental)

An implementation of the Traceway backend and the Playwright runner in Java 27. It serves the same HTTP API and dashboard as the Go backend, reads the same environment variables and works on the same databases, so a deployment can be moved to it and back.

**It is experimental.** The Go backend in [`../backend`](../backend) is the product and the reference: features and fixes go there first, and where the two differ, Go is right. Keep a backup of the databases, and read [the known differences](#known-differences) first.

It is a Spring Boot application (Spring MVC on Jetty, `JdbcClient` on HikariCP, Jackson) in the usual layers: controllers, services, repositories, models and DTOs. [CONVENTIONS.md](CONVENTIONS.md) says how the code is laid out, and [PARITY.md](PARITY.md) names the class for every Go controller, middleware and worker.

## Build and run

You need JDK 27 and Maven, or [mise](https://mise.jdx.dev), which installs both. The jar packages the migrations, the email templates and the prebuilt dashboard from the Go tree next to this directory.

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

All start the same jar. Without a launcher, name the storage with `-Dtraceway.storage=sqlite|duckdb|pgch` or `TRACEWAY_STORAGE`. ClickHouse's HTTP address is derived from `CLICKHOUSE_SERVER` and `CLICKHOUSE_TLS`; `CLICKHOUSE_HTTP_URL` overrides it. Rows are inserted as blocks of columns (`Native`), the format that costs ClickHouse least, and read as `RowBinary`. A server that knows `materialize_skip_indexes_on_insert` builds the skip indexes of new rows when it merges them, not during the insert. `TRACEWAY_JAVA_OPTS` replaces the JVM options, `-Xmx512m -XX:NewRatio=1 -XX:+UseParallelGC`: half of the heap is for new objects, which is what large uploads are made of. The heap limit does not cover DuckDB, which `DUCKDB_MEMORY_LIMIT` does.

Gzip is read and written with `libdeflate`, and data goes to and from ClickHouse in LZ4 with `liblz4`, where the system has these libraries, as the image does (`libdeflate0` and `liblz4-1` on Debian). Without them the JDK's zlib and the bundled zstd do the same work in about twice the time.

Requests run on virtual threads, carried by one platform thread more than there are CPUs. SQLite, DuckDB and long computations hold on to theirs, so for each request that does for more than 20 ms the server adds another, up to 16, and takes it back afterwards. `-Djdk.virtualThreadScheduler.parallelism` in `TRACEWAY_JAVA_OPTS` sets a fixed number.

## Docker image

No image is published. Build it from the repository's root, where `STORAGE` is `sqlite`, `duckdb` or `pgch`:

```sh
docker build -f Dockerfile.java-experimental --build-arg STORAGE=duckdb -t traceway-java-experimental:duckdb .
python3 backend-rust/tests/image.py traceway-java-experimental:duckdb duckdb

docker run -d -p 8082:8082 -v traceway-java:/data -e JWT_SECRET="$(openssl rand -hex 32)" traceway-java-experimental:duckdb
```

The second command starts the image as a user would and checks sign-up, ingest, reads, the dashboard and a restart. `/data` holds the databases and stored files; the `pgch` image keeps files in `/app/storage`. The server runs as user 10001, unlike the Go image, so a volume the Go image used needs `chown -R 10001:10001` once.

Give the `duckdb` image at least 2 GB of memory and set `DUCKDB_MEMORY_LIMIT` to about half of it. The Java heap (512 MB by default, `TRACEWAY_JAVA_OPTS`) comes on top of DuckDB's own memory: in a 1 GB container with a 500 MB limit, uploads of 4,096 log records got the server killed for memory.

The `sqlite` image runs in 1 GB, with `SQLITE_CACHE_SIZE_MB=32`. The default is 512 for each of four connections, as in Go, and for a fifth that only writes uploads, and suits a large machine: in a 1 GB container it got the server killed for memory during the same uploads in one of four runs. With 32 it stayed near 600 MB.

## Recording what the server does

JDK Flight Recorder shows where a running server spends its CPU time, what it allocates and what it waits for. The image has `jcmd` to start a recording:

```sh
docker exec NAME /opt/jre/bin/jcmd 1 JFR.start duration=30s filename=/tmp/load.jfr settings=profile jdk.CPUTimeSample#enabled=true
docker cp NAME:/tmp/load.jfr .          # after the 30 seconds
jfr view cpu-time-hot-methods load.jfr  # or open it in JDK Mission Control
```

SQLite and DuckDB are native code, which a recording shows as one method, such as `NativeDB.step`. `perf` looks into them.

## Tests

`mvn package` runs the unit tests. Behavior is checked from outside, with the suites in [`../backend-rust/tests`](../backend-rust/tests) that also run against Go:

```sh
SERVER=$PWD/bin/traceway-java python3 ../backend-rust/tests/accounts.py
./check.sh logs contract.Contract.test_log_query                     # builds first; SKIP_BUILD=1 does not
STORAGE=pgch ./check.sh accounts.Accounts.test_project               # on disposable PostgreSQL and ClickHouse servers
```

Suites that compare two servers also need `REFERENCE`, a Go binary built from `../backend`.

## Extensions

An application can run the server in its own process and add to it. An extension is a set of Spring components: the server makes them together with its own, so they can have its beans injected and use its annotations. [`ExampleApplication`](src/test/java/example/ExampleApplication.java) uses everything there is:

```java
@Configuration(proxyBeanMethods = false)
@Import({Billing.class, BillingController.class})
public class CloudApplication {
    public static void main(String[] args) {
        Traceway.standalone(CloudApplication.class);
    }
}

@Service
class Billing implements PlanLimits, ReportListener {
    @Override
    public void checkProjects(int organizationId) {
        if (isFull(organizationId)) {
            throw ApiException.invalid("Your plan includes 2 projects.");
        }
    }

    @Override
    public void stored(ReportEvent event) { ... }
}
```

| Bean | Go | |
|---|---|---|
| `@RestController` | `ExtensionRoutes` | with `@SignedIn`, `@OrganizationAccess`, `@CurrentUser` and the other annotations; a path without a credential annotation is refused |
| `@AgentAccess` on its methods | `AllowAgentRoute` | opens them to personal access tokens, the CLI and MCP clients |
| `PlanLimits` | the limit hooks | in the transaction that creates one more |
| `IngestPlan` | `IngestPermission` | what an organization's uploads may still store |
| `ReportListener`, `AlertListener` | report, alert and shutdown hooks | alert listeners run in a savepoint of the alert's transaction |
| `RegistrationListener` | `PostRegistrationHooks`, `PostRegistrationRequestHooks` | the request is in Spring's `RequestContextHolder` |
| `PostgresMigrations` | `ExtensionPostgresMigrations` | with a ledger of its own, in steps or atomic |
| `EmailTemplate` | `RegisterEmailTemplates` | |
| `StartupTask` | `PostStartupHooks` | |
| `IngestSlots`, `AsyncInserts` | `IngestSlotsPerCPU`, `AsyncInsertDefault`, `AsyncInsertPoolSize` | defaults that the environment overrides |

`Traceway.embedded()` is Go's `Run` with options: a server with SQLite or DuckDB for the telemetry of an application that has a purpose of its own ([`HostApplication`](src/test/java/example/HostApplication.java)). It never reads `JWT_SECRET` or a database address from the environment, which belongs to that application, and leaves its signals alone. A process can start one server.

## Known differences

Found by comparing answers with Go's, and left on purpose.

**Errors**

- Issues the server reports about itself carry Java's error types, messages and frames. Go puts what it was doing in front of the message, as in `failed to list saved filters: ...`; here the frames say it (`self_monitoring.test_errors_carry_frames` and `StoreErrors.test_messages`).
- On SQLite and DuckDB the trace of a log list has no `logs.decode_rows` span: attributes go from the database to the answer as text, so there is no such step (`self_monitoring.ChildSpans.test_handlers`).
- On DuckDB a log list has the spans `logs.count` and `logs.fetch`, as on SQLite, where Go has `logs.fetch_and_count`: counting next to the rows reads every column of every match.
- Lists answer an empty page for a page number near 2^62, where Go's offset overflows and it answers 500.
- A post-mortem created on PostgreSQL has a time rounded to microseconds, like the row, where Go answers the time before it was stored.

**Empty answers.** As on the Rust server, a list of telemetry without rows is `[]` on every storage, and a log without attributes has `{}`. Go answers `null` for some of them, depending on the storage. The time of a distribution over a whole range is the start of the range, where Go sometimes answers the start of the slice it was stored in.

**Uploads.** What is stored and answered is the same, but more uploads are processed and written at once.

- Without `INGEST_MAX_CONCURRENT` there are 16 places per CPU. An upload takes one for every 128 KB, four at most, so there are up to 16 small ones or 4 large ones, where Go always takes 4. `INGEST_SLOTS_PER_CPU` sets another number than 16. With `INGEST_MAX_CONCURRENT` set, it counts uploads as in Go.
- DuckDB moves its log into the database file when it has 128 MB, not 16: every time it compresses the last rows of a table again. After a crash there is that much more to read at the start. `DUCKDB_CHECKPOINT_THRESHOLD` sets another size.
- Uploads that wait for the same store are written together: in one transaction on SQLite and DuckDB, in one insert per table on ClickHouse. If the store refuses the rows of one, each is written again on its own, so only that one fails.

**Refused requests.** The status is the same unless the list says otherwise; the message can differ.

- A field that breaks a rule about the shape of a request (400) is named, as in `pagination.pageSize must be less than or equal to 100`, where Go often answers `Invalid request body`. When a request breaks several rules, another one may be reported first.
- A field of the wrong JSON type is refused on every list that takes it, also where Go ignores the field; `rootFilter` and `methodFilter` of `POST /api/endpoints` are ignored where Go refuses them.
- `HEAD /mcp` answers 405. A body that is both too large and no JSON answers 413, where Go answers 400 when its decoder finds the mistake first. A token request that is both too frequent and too large answers 429, not 413. Preferences of a deleted account answer 401. `null` as the body of a request for a dashboard link means no options.
- The test of a stored contact method of a type that does not exist answers 404, not 422.

**Embedding.** A setting that an embedded server refuses is an exception, where Go ends the process.

**HTTP.** Jetty parses the requests and writes the answers, so what Go's server does with a malformed request is not repeated to the letter. No browser, SDK or proxy sends any of the following, except that every answer has a `Date` and its headers come in another order. `backend-rust/tests/http1.py` compares bytes and fails for all of it.

| Request | Go | Java |
|---|---|---|
| `HEAD` of a `GET` route of the API | 404 | 200, without the body |
| `*`, or a path that starts with `/../` | the path is cleaned up | 400 |
| `;x` or `#x` at the end of a path | part of the name: 404 | ignored |
| a raw byte in the target that is not UTF-8 | kept | becomes U+FFFD, since Jetty decodes the target as UTF-8 |
| a line feed in the target | 400 | 505 |
| `GET / HTTP/2.0`, `HTTP/1` | 505, 400 | 426, 505 |
| `PRI * HTTP/2.0`, how a client opens HTTP/2 without asking | the dashboard | 505 |
| `HTTP/1.2` and other minor versions | served | 505 |
| HTTP/1.0 | answered as HTTP/1.0 | answered as HTTP/1.1, and closed all the same |
| `CONNECT` | the dashboard | 400 |
| `Host: a,b` | served | 400 |
| an unknown `Transfer-Encoding` | 501 | 400 |
| `Transfer-Encoding` with HTTP/1.0 | ignored | 501, or it is read |
| `Connection: keep-alive, close` with HTTP/1.0 | stays open | closes |
| `Trailer: Content-Length` | 400 | served |
| both `Content-Length` and `Transfer-Encoding` | served | 400 |
| a chunk size followed by a space | accepted | 400 |
| more bytes after a body than its length, that are not a request | answered with 400 | the connection closes sooner |
| a body that ends too soon | sometimes closed without saying so | says `Connection: close` when it closes |
