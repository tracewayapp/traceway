# SQLite API characterization

Reference commit `f11723ebc`, default Go build. Each test starts with empty files. The process receives only PATH, PORTS, SQLITE_PATH, APP_BASE_URL and a fresh JWT_SECRET. All data is synthetic. The test runner accepts SERVER and an optional RESTART path for cross-language storage checks.

## Observed boundaries

| Contract | Successful behavior | Edge cases and failures |
|---|---|---|
| Registration | A new self-hosted organization gives its first user the owner role. Project registration returns both a singular project and a projects list. | Malformed JSON, missing fields, short password, unknown framework or incomplete project pair return 400. Even the late project failure leaves no organization. A second organization returns 409. |
| Password login | Returns the account, membership, visible projects and token. Login bundle re-reads the account. | Malformed input and bad credentials have the same 401. Unknown scope returns 400 after authentication. Above 64 KiB returns 413. Attempt 11 in one minute returns 429, even for invalid input. |
| Access | A project bearer writes OTLP. A dashboard JWT reads account and project data. | Missing or invalid JWT and swapped credential types return 401. A missing project ID gives 400, an inaccessible UUID gives 403. Creating in an unrelated organization gives 403. Punctuation in a new project name gives 422. |
| Preferences | Initial layout is tree, all three switches off, language empty. Language and layout update independently. Locale accepts en, zh-CN or empty. | Unsupported locales and layouts return 422, malformed bodies return 400. |
| Saved filters | Trim names, order keys, preserve repeated value order, encode spaces with +, drop projectId and empty values. Renaming retains creator and query. | Empty or over 100 characters, case-insensitive duplicate, malformed escape, empty effective query and over 8 KiB encoded return 422. A second delete returns 404. Empty list is an array. |
| OTLP logs | Plain and gzip JSON. Fall back to observed time. Lowercase hex IDs, uppercase severity, string-valued attributes, event.name populated. | Omit traceway.debug_ids. Bad JSON, gzip and malformed protobuf give 400. Decompressed body above 10 MiB gives 413. |
| Log search | Newest first, 1-based pages, inclusive endpoints. Text substring ignores ASCII case. Exact service, scope, trace, severity floor, attribute equality, contains and existence work. Negated existence includes missing keys. Histogram includes empty buckets and groups by severity. | Empty search returns null data. Over 500 rows per page, malformed trace, whole trace without ID and retired selector give 400. Wide unfiltered body search and reversed histogram give 422. Separate projects remain isolated except for an explicit organization-wide trace. |
| Metrics | Three OTLP gauge points 0, 1, 2 give mean 1, min 0, max 2, sum 3, count 3, last 2. Whole-range timestamp is the lower bound. Count uses unit count. Grouping and discovery expose room and server_name. | Missing tag match gives an empty series map. Unknown aggregation, missing name, reversed dates, over 50 queries or over 20 filters give 422. |
| Restart | Existing JWT, language, password and six log rows survive a process restart with the same signing key and files. | Tests switch binaries only after stopping the writer. Never run two instances over the same files. |

These observations cover the scenarios in tests/contract.py. They do not establish parity for the rest of the server. In particular, account recovery, SSO, concurrent membership changes, browser-specific event promotion, alerts, concurrent writes, large databases and the non-SQLite storage engines require additional tests.

## CLI and agent access

The two editions use separate XDG directories. A password from stdin produces a scoped session, a refresh token and a private state file (0600). A fresh login leaves the project unselected. The JSON project list omits ingest tokens. A field projection on logs keeps pagination intact. CLI pagination stops at 100 even though the API accepts 500. Invalid page, sort direction and duration exit 2 with JSON errors, as does a missing project. Missing credentials exit 4. A scoped JWT cannot read account preferences.

Refresh replaces the token and preserves scope. An immediate retry returns the same token set. Logout revokes the family, including a rotated token. The write edition needs confirmation in addition to the organization's agent opt-in. Noninteractive mark-slow without confirmation exits 2, a refused write exits 4, and an authorized change is visible to the dashboard. The read edition cannot use the write edition's state.

## Trace and endpoint contracts

The mixed export in tests/traces.py has a root HTTP server, a local nested HTTP server, a client DB span, a consumer and a zero span ID. Go accepts four, reports one rejection in partialSuccess, and promotes one endpoint and one task. Resending it leaves four search hits but two endpoint occurrences. Search retains service facets and supports substring, kind, trace, duration and missing-key filters. Unknown kind, malformed ID, more than 31 days, missing attribute value and negative duration return 422. Graphs show ordered rows and a DB statement preview. The attribute read omits debug IDs. An anchor 25 hours away gives 404. The CLI projects endpoint and count fields and reads an absent slow threshold as zero.

## Issues from OTLP logs

`tests/issues.py` locks down SQLite behavior. An exception event produces a header and stack. The hash normalizes varying error messages, directories and columns after line one. A message event uses its trimmed body verbatim for hashing, falling back to exception.message. Empty messages and ordinary logs produce no issue. Either eventName or the event.name attribute can identify events. Readable issue attributes omit the stack, event name and explicit exception ID. An explicit UUID wins. Otherwise identical records have stable project-specific IDs. SQLite still appends a row on retry, doubling counts, even when the IDs match.

Grouping defaults to descending count with hash ties ascending. The API accepts last_seen or first_seen and an optional _asc suffix. The CLI translates camel case names, defaulting to lastSeen. SQLite search uses a case-insensitive literal substring even for regex. The issues and messages filters select by type. The trend covers every occurrence of that hash over the last day independent of text filtering. Missing groups return 404, malformed occurrence UUIDs return 400. The CLI requires --recorded-at for occurrence and omits projectId from occurrence rows.

An exception event on an HTTP server span yields an endpoint occurrence with its span ID. Span-level exception attributes are a fallback only, so they do not count a second time when the event is present.

## Personal access tokens

`tests/tokens.py` checks the default read scope, explicit traceway:read, write scope and invalid scopes. Trimmed names must be 1–100 Unicode characters. An expiry, when set, must be 1–3650 days. Write access requires an expiry of at most 90 days. The create response carries the token once. Lists include its first 12 characters. An agent cannot revoke tokens. A dashboard revocation invalidates the token immediately, removes it from lists and returns 404 on repeat.

Creating a token with an agent requires write scope, a selected project and organization opt-in. Even then the new token must be read-only. The write CLI requires a selected project even to list tokens. An explicit expiry of zero is invalid. Noninteractive creation requires --yes.

## Device sign-in

`tests/device.py` covers the CLI, MCP and write CLI client IDs. An empty client ID defaults to the read CLI. Unknown IDs fail with invalid_client. The verification code lasts 600 seconds and is case-insensitive. The first pending poll returns authorization_pending, a second immediate poll returns slow_down. A denied code stays denied and cannot be approved. The consent response shows the account, organization roles, project counts and write opt-in. Approval issues the client's fixed scope exactly once. A second redemption returns expired_token. The CLI declines a noninteractive browser login unless --no-browser is given. The end-to-end CLI test approves a real code via the local API and then lists projects.

## Archive and restore

`tests/archive.py` exercises both archive states. Empty input returns 400 and 101 hashes return 422. Repeating the same hash 100 times counts as 100 in the response. The group is hidden unless includeArchived is set. Restoring it shows the existing occurrences again. Archive alone leaves on-call pages open. With resolvePages the matching new_error and error_regression pages resolve once, pending notifications and queued deliveries are cancelled, and check_down pages stay open. Fixtures use a disposable database and outbox deliveries scheduled in the future. The write CLI requires confirmation.

## Stored OTLP and cross-runtime restarts

`tests/traces.py` reads one stored span as an OTLP export. The original debug IDs survive there, adjacent spans stay out, and re-exporting the gzip-compressed protobuf into another project preserves its bytes for this fixture. An uppercase trace ID resolves. Missing time and malformed span IDs give 400. A different project or a time anchor over 24 hours away gives 404. Chronological order puts an exact second before a later fractional timestamp within that second.

The restart test uses six log rows, four accepted spans, a message/exception batch and three metric points. The next process reuses the dashboard JWT, password, language, PAT and refresh family, searches the spans, finds the issue by UUID and sums the metric. Both restart directions use disposable databases.

## Members, overrides and agent activity

`tests/members.py` adds a second account to a disposable database. Read-only members see masked project tokens. A project-level user override restores the token but leaves organization-level project creation forbidden. Promotion to admin makes stored overrides inert. Demotion reactivates them. Setting an override on an admin returns 422. Clearing it restores the organization role. A role outside the allowed set returns 400, an owner cannot be demoted, and a missing member returns 404.

Organization activity includes successful agent writes and writes denied by opt-in. It lists the latest first, caps pageSize at 100 and returns the credential reference and name. An agent and a regular read-only member both get 403 on this route. The CLI member list requires an explicit positive organization ID and admin rights.

## Legacy client compatibility

The internal fixture in `tests/native.py` checks the stored rows after ingestion and the legacy response shape. A wrong top-level key is ignored. The whole batch fails validation for a null frame, exception or session, or a malformed timestamp. Null traces and child spans are skipped. A run becomes a root with its original UUID as both IDs. A child without an explicit parent attaches to the root. Protobuf export uses an eight-byte SHA-256 mapping and carries the original ID. A 404 groups as UNMATCHED. A healthy probe is dropped unless another frame in the same report contains an exception on that trace. The server name overrides a conflicting metric tag. A session update from another project must have no effect, and a repeated start preserves the stored end.

The recording fixture checks 1–100 segments, discards non-object event entries and links a clip to a server-generated exception UUID. A recording keyed by session ID gets a separate file for each segment index. The test allows the Go upload queue six seconds to flush.

With INGEST_MAX_CONCURRENT=2 and INGEST_ADMISSION_WAIT_SECONDS=0, Go started returning 503 with Retry-After at four simultaneous writers. The initial Rust binary accepted all 64 requests per step through 32 writers. Its p95 at 32 writers was 2489 ms. The overload test checks every successful batch by its unique body prefix, in addition to the API row count.

## Query language references

The pinned Go commit provides PromQL. The additional LogQL reference is the local logql branch at 0a266b230. Run tests/queries.py against that build, or select Queries.test_promql alone at the pinned commit. Both cases use real ingested rows. They exercise range boundaries, instant evaluation, discovery, Basic credentials on form POSTs, bearer GETs and whole-range dashboard results. A conflicting query-string project must never displace the path project. Prometheus carries the last sample forward, handles a counter starting at zero in rate, and encodes samples as strings. Loki distinguishes stream labels from per-line metadata, returns log timestamps as nanosecond strings and refuses instant stream queries. Widgets use numeric values.

The initial Go query_range microbenchmark (tests/queries.py --bench, logql branch) measured median/p95 of 350.5/486.0 µs for PromQL and 314.7/416.8 µs for LogQL over three rows, ten warmups and 100 requests each.

## Source maps

The Go reference accepts multipart files with map and JavaScript extensions and counts accepted files only. A project ingest credential and a superseded upload credential both receive 401. Native JS uses the project's framework, and an ECMA-426 ID can select an artifact whose base name differs. OTLP needs a JavaScript language or matching scope even on a browser project. The V8 fixture uses a URL with a query string and checks both original function and one-based source coordinates. tests/symbols.py --bench verified 110 grouped occurrences and measured 253.7/306.3 µs median/p95 after the first ten on Go.

## Monitoring and delivery

tests/monitors.py uses one local HTTP server as a probe target and webhook receiver. At threshold two, the first failure leaves status unknown, the second opens one incident, a third sends no extra message and one success closes it. Recovery severity is info even on a critical rule. The test verifies raw-body HMAC signatures, delivered messages, notification history and recorded probes separately. A paused check accepts a manual queue entry and rejects a second one. The Go list benchmark (--bench) gave median/p95 196.9/229.7 µs across 100 requests after ten warmups.

## DuckDB storage

The Go build with telemetry_duckdb passed tests/duckdb.sh, including restart, grouped issues and monitor delivery. Telemetry uses the DuckDB migrations and a separate _telemetry.duckdb file. Config data stays in SQLite. DuckDB stores timestamps at microsecond precision, JSON strings as VARCHAR and trace times as unsigned integers. An aggregate read needs explicit selection of its representative row. Go measured 8408.4/11606.3 µs median/p95 per mixed native report (tests/native.py --bench). The ramp measured 144,501 log rows/s with 64 clients.

## Alerting command editions

The read CLI can validate structural JSON for a write action offline. A valid document can still fail nested or referenced-entity checks on the server. Unknown top-level fields, a second JSON document, non-positive IDs and invalid monitor bounds fail validation. A write needs a project context, a separate profile, confirmation and organization opt-in. The command returns the API object for creates, updates, toggles, snoozes and deletes. The Go channels validate create invocation with stdin took 2980.7/6281.5 µs median/p95 including process startup (100 runs after ten warmups during load).

## Mobile build matching and grouping

The Go reference passed all three mobile cases. An Android mapping is recognized by its contents. A missing build identifier returns 400, an identifier without hexadecimal digits or hyphens returns 422, and an ingest token cannot authorize the upload. The fixture checks an exact R8 build match and a missing build, including inlined Kotlin or Java frames. The same mapping is selected by OTLP resource attributes. Crash grouping ignores operating system frames if there are app frames. Tests pin hashes through APK path changes, build IDs, native offsets, Java line numbers, iOS image names, Swift symbols and an unparseable hang report.

## External storage and restarts

`tests/pgch.sh` runs each scenario against an isolated PostgreSQL and ClickHouse pair. The two servers use different ClickHouse transports. A single OTel resource in embedded storage splits into resource, scope and span protobufs in ClickHouse. The restart tests check the raw span after swapping binaries in both directions. Dirty migrations fail startup. Rust selects a storage pair at build time and rejects conflicting DB_TYPE values. These tests cover fresh schemas, a same-version restart and a subset of data. They do not prove compatibility for in-place upgrades or concurrent replicas.

## Alert and chart boundaries

A batch of repeated exceptions sends one signed new-error webhook per rule and hash. An ignore pattern matches the error class case-insensitively. A matching archived error triggers a regression on the next report. Rule cooldown applies independently to each rule and hash. Both native and OTLP reports are tested. The probe history and charts default to 24 hours. An invalid status filter is a 400. An absent monitor returns an empty series. The monitor series counts missed checks separately and excludes them from latency. A seven-minute step catches implementations anchored to midnight and tests the bundled SQLite build without optional math extensions. Notification history search includes the channel, rule and subject.

## Query operators

`tests/queries.py` compares vector filtering with bool comparisons, scalar-left expressions, group_left and group_right, ignoring and on, set membership, an offset, a clamp and an interpolated range quantile. The LogQL cases exercise a regex with a named capture, a numeric comparison, label substitution, positive and negative line filters, logfmt and a numeric unwrap. They are small fixtures. Neither query language has an exhaustive conformance suite here.

## DWARF files and mobile traces

`tests/dwarf.py` compares the rendered stack, including preamble and numbering, against repository fixtures. The iOS cases identify a Mach-O slice by UUID and preserve the image plus offset when a framework has no symbols. The Dart cases use ELF build IDs when present, reject a conflicting explicit ID and require an explicit ID for a file without a build note. They exercise architecture aliases, rejection of path components and inline frames in Dart 2.19.6, 3.0.0, 3.10.1 and a Flutter 3.10.1 build. The Rust reader uses object and addr2line directly. It does not create the Go flat index, run a shared symbol cache or cover every source path normalization and demangling case.

## Monitor transport and notifications

`tests/probes.py` spins up loopback listeners and a temporary certificate. The days remaining count includes only full days. A certificate created for ten days has nine full days left by the first check. The HTTP probe retains the TLS lifetime when verification is skipped. A TCP match can span multiple reads. A non-TLS probe with an expiry assertion fails that assertion. In restricted mode the API refuses private HTTP destinations at save time and the worker blocks a TCP connection to loopback. The public-address save test uses a disabled check pointing at a documentation address and makes no connection.

`tests/channels.py` checks validation and round trips for Slack, Telegram, GitHub, Pushover and email. It captures Slack-compatible posts and SMTP multipart email locally on channel test and new-error delivery, then verifies delivery history. The tests use no external provider accounts. Rust unit tests inspect the other providers' requests before sending, including Unicode limits and recovery priority. SMTP with credentials requires STARTTLS in this build. The email adapter renders the existing test, alert, incident and issue templates. Provider rejection details, redirects and retries still need wider coverage.

## Browser runner API

`tests/runner.py` exercises the backend side of the remote protocol. The test claims a browser job with one identity and submits a synthetic failure, then a recovery. The server rejects the wrong secret, denies agent-authored browser scripts even with write opt-in, rejects a bad status and ignores results with a missing, foreign or already completed claim. A failure saves the screenshot and the last 16 KiB of output. Recovery saves neither. The output endpoint requires a project prefix and a log suffix. A fake runner supplies these bytes in the test. This suite does not launch a browser or run user scripts.

## Rejection during upload

The server can answer an invalid bearer token or a saturated gate before the client finishes sending a body. The next request on that socket could fail with a broken pipe. The Rust server now closes connections explicitly on credential rejection before body buffering. For an authenticated batch that cannot acquire admission, it drains small bodies within a short deadline. The [burst report](LOAD.md) records the measurements and limits.
