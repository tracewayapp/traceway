# Behavior and edge cases

What this server answers where that is not obvious, and the suite in `tests/` that holds it. The tests start with empty files, a fresh signing secret and synthetic data.

## Where this server differs from Go

The two share their routes, JSON fields, stored formats, hashes, tokens and environment variables. These answers differ on purpose, because the Go one follows from its libraries rather than from the product.

| Area | This server |
|---|---|
| Methods | A known path with the wrong method answers 405 with `Allow`. `HEAD` works wherever `GET` does. A trailing slash is another path, not a redirect. |
| Bodies | A body must be one JSON object. Keys match exactly, a top-level `null` member counts as left out, and nothing may follow the object. The error says what is wrong and where. Nesting stops at 128 levels, in protobuf at 100. |
| Order of checks | A malformed body or id answers 400 before anything is looked up. An id that is 0 or negative is simply not found. |
| Dates | A list without `fromDate` starts at the beginning. One without `toDate` answers 400. |
| Nothing there | An empty list is `[]` and a record without attributes has `{}`, never `null`. |
| CORS | A preflight answers 200 and lists header names in lower case. |
| Encodings | Uploads may be gzipped or plain. JSON text with broken UTF-8 or half a surrogate pair is repaired, not refused. In protobuf, broken UTF-8 and a field with another wire type than OTLP gives it answer 400. |
| Stored spans | A parent id of zeros is no parent. Protobuf fields that this server does not know are left out of the stored payload, and `entity_refs` of the resource column. |
| Limits | A request target over 64 KiB answers 414. `Retry-After` is sent where waiting helps. A query may hold 16 KiB and 250 operators and brackets. An upload whose records would take far more memory than its body answers 413: over 250,000 items in one `/api/report`, or 16 million fields in one OTLP body. A profile's stacks are counted once each, however many samples share them. |
| PromQL | Parse errors come without positions. `format_query` has its own layout. `offset nan`, ranges and subquery steps under a millisecond and an empty `match[]={}` are refused. |
| LogQL | `and` binds tighter than `or` in label filters. `offset` and `@` belong to a range aggregation. A template's functions are checked when the query is read, and `range`, `with`, `define`, `block` and variables are refused. Ranges keep fractions of a millisecond. |
| TraceQL | A query past its deadline answers 504, never a part of its results. |
| MCP | JSON-RPC's own error codes. A second event stream of a session answers 409, a foreign `Host` 403. |
| Outbound requests | They follow `HTTP_PROXY`, `HTTPS_PROXY` and `NO_PROXY` and use the certificates of the system. |
| Equal rows | A list breaks ties by id, so that each row is on one page. |
| Self-monitoring | Errors read `<step>: <cause>` and their frames name Rust functions, so an instance that switches servers gets its own issues once. |

## Observed boundaries

| Contract | Successful behavior | Edge cases and failures |
|---|---|---|
| Registration | A new self-hosted organization gives its first user the owner role. Project registration returns both a singular project and a projects list. | Malformed JSON, missing fields, short password, unknown framework or incomplete project pair return 400. Even the late project failure leaves no organization. A second organization returns 409. |
| Password login | Returns the account, membership, visible projects and token. Login bundle re-reads the account. | Malformed input and bad credentials have the same 401. Unknown scope returns 400 after authentication. Above 64 KiB returns 413. Attempt 11 in one minute returns 429, even for invalid input. |
| Access | A project bearer writes OTLP. A dashboard JWT reads account and project data. | Missing or invalid JWT and swapped credential types return 401. A missing project ID gives 400, an inaccessible UUID gives 403. Creating in an unrelated organization gives 403. Punctuation in a new project name gives 422. |
| Preferences | Initial layout is tree, all three switches off, language empty. Language and layout update independently. Locale accepts en, zh-CN or empty. | Unsupported locales and layouts return 422, malformed bodies return 400. |
| Saved filters | Trim names, order keys, preserve repeated value order, encode spaces with +, drop projectId and empty values. Renaming retains creator and query. A filter is shared by the project or personal (`visibility`, `ownerId`): members see the shared ones and their own, and a read-only member can still keep personal ones. Names and the limit of 100 count within the shared ones or one's own. Pages other than logs and spans store the chips of the filter bar in their order. | Empty or over 100 characters, case-insensitive duplicate, malformed escape, empty effective query, unknown visibility, a change of visibility, a chip the page does not have and over 8 KiB encoded return 422. A shared filter without write access returns 403. A second delete and someone else's personal filter return 404. Empty list is an array. |
| OTLP logs | Plain and gzip JSON. Fall back to observed time. Lowercase hex IDs, uppercase severity, string-valued attributes, event.name populated. | Omit traceway.debug_ids. Bad JSON, gzip and malformed protobuf give 400. Decompressed body above 10 MiB gives 413. |
| Log search | Newest first, 1-based pages, inclusive endpoints. Text substring ignores ASCII case. Exact service, scope, trace, severity floor, attribute equality, contains and existence work. Built-in fields take `=`, `!=` and, for service and scope, `~=` and `!~=`; up to 20 `fieldFilters` add conditions on the same fields, and all must hold. Negated existence includes missing keys. Histogram includes empty buckets and groups by severity. | Empty search returns an empty list. Over 500 rows per page, malformed trace, whole trace without ID retired selector and an operator or field filter that does not fit give 400. Wide unfiltered body search and reversed histogram give 422. Separate projects remain isolated except for an explicit organization-wide trace. |
| Filter suggestions | `suggest` in the body of the logs, organization logs, spans, sessions and endpoint request lists answers `{suggestions}` instead of rows: attribute keys, or the values of a key or field, from everything the filters select and not only the page. At most 40, distinct and in order; with a search the shortest match comes first. Values over 256 characters are left out. | A range over 90 days or not above zero, an unknown key or field, and a read over 4 seconds return 422. An organization without projects and a rule without triggers give an empty list. |
| Metrics | Three OTLP gauge points 0, 1, 2 give mean 1, min 0, max 2, sum 3, count 3, last 2. Whole-range timestamp is the lower bound. Count uses unit count. Grouping and discovery expose room and server_name. | Missing tag match gives an empty series map. Unknown aggregation, missing name, reversed dates, over 50 queries or over 20 filters give 422. |
| Restart | Existing JWT, language, password and six log rows survive a process restart with the same signing key and files. | Tests switch binaries only after stopping the writer. Never run two instances over the same files. |

The table covers `tests/contract.py`.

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

Both servers keep a compiled index beside each uploaded file, under the same name with the extension `.tw`, and read each other's: `TWSM` 1 for a source map with its bundle, `TWIO` 1 for a dSYM, `TWDF` 3 for Dart symbols. The bytes are the same whichever server wrote them. `backend/app/symbolicator/testdata/indexes.sha256` holds the hash of the index of every fixture, and a test on each side checks it (`index_contract_test.go`, `index_tests` in `src/symbols/`): a change of the format or of what goes into it has to be made in both and needs a new version number, since a valid index is never rebuilt. An index with another version, a wrong length or a broken table is built again. An upload deletes the index of the file it replaces. Go also writes `TWR8` files for R8 mappings in its disk cache mode, which Rust neither reads nor writes.

Functions are named as Go names them: the scopes of the minified bundle give the position of the name of the function around a frame, and the map gives its original name. One scan finds those scopes on both servers. It does not recurse, so no bundle can overflow the stack, and it refuses a bundle whose brackets do not match or that nests more than 10,000 levels deep, which then resolves without names. The Rust source is `backend/app/symbolicator/sourcemap/scopes/oxc-shim/src/scopes.rs`: this server compiles that file, and a Go build with `-tags oxc` links it through cgo. Any other Go build uses its port, `scopes/scan.go`. Change both together: `scopes/testdata/scopes.json` lists scripts with their scopes, and a test on each side checks it. Every value of `SYMBOLICATOR_PARSER` that Go takes (`scan`, `oxc`, and `goja` for the parser the scan replaced) is accepted and changes nothing here. An index written by an older Go server with goja stays in use, so its frames can carry other names or none. Function names do not change an issue's hash, with one exception on both servers: a name with a colon after its first word, such as that of `{"node:"(){}}`, is read as an error line and enters it.

A compiled file is shared by all requests, built by one of them at a time and dropped least recently used first (200 files, 500 MB). A missing file is not asked for again for 5 seconds (Go: a minute, doubling to 15), a failing one for 15 seconds, doubling to a minute (Go: to 15), and an upload through the same server ends that at once. Another server or replica keeps what it has in memory, on Go and on Rust, so a file replaced under the same name is seen there only after it leaves the cache. Debug ids avoid this.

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

`tests/dwarf.py` compares the rendered stack, including preamble and numbering, against repository fixtures. The iOS cases identify a Mach-O slice by UUID and preserve the image plus offset when a framework has no symbols. The Dart cases use ELF build IDs when present, reject a conflicting explicit ID and require an explicit ID for a file without a build note. They exercise architecture aliases, rejection of path components and inline frames in Dart 2.19.6, 3.0.0, 3.10.1 and a Flutter 3.10.1 build. The Rust reader compiles Go's flat index (see Source maps) and prints the short function name and the normalized path Go prints. A C++ dSYM and a Flutter framework file pin both.

## Monitor transport and notifications

`tests/probes.py` spins up loopback listeners and a temporary certificate. The days remaining count includes only full days. A certificate created for ten days has nine full days left by the first check. The HTTP probe retains the TLS lifetime when verification is skipped. A TCP match can span multiple reads. A non-TLS probe with an expiry assertion fails that assertion. In restricted mode the API refuses private HTTP destinations at save time and the worker blocks a TCP connection to loopback. The public-address save test uses a disabled check pointing at a documentation address and makes no connection.

`tests/channels.py` checks validation and round trips for Slack, Telegram, GitHub, Pushover and email. It captures Slack-compatible posts and SMTP multipart email locally on channel test and new-error delivery, then verifies delivery history. The tests use no external provider accounts. Rust unit tests inspect the other providers' requests before sending, including Unicode limits and recovery priority. SMTP with credentials requires STARTTLS in this build. The email adapter renders the existing test, alert, incident and issue templates. Provider rejection details, redirects and retries still need wider coverage.

## Browser runner API

`tests/runner.py` exercises the backend side of the remote protocol. The test claims a browser job with one identity and submits a synthetic failure, then a recovery. The server rejects the wrong secret, denies agent-authored browser scripts even with write opt-in, rejects a bad status and ignores results with a missing, foreign or already completed claim. A failure saves the screenshot and the last 16 KiB of output. Recovery saves neither. The output endpoint requires a project prefix and a log suffix. A fake runner supplies these bytes in the test. This suite does not launch a browser or run user scripts.

## Rejection during upload

The server can answer an invalid bearer token or a saturated gate before the client finishes sending a body. The next request on that socket could fail with a broken pipe. The Rust server now closes connections explicitly on credential rejection before body buffering. For an authenticated batch that cannot acquire admission, it drains small bodies within a short deadline. The [burst report](LOAD.md) records the measurements and limits.

## First start, cleanup and restarts

`tests/startup.py` applies a bootstrap file with two users and two projects. A missing display name takes the email's local part and the default timezone is UTC. The owner sees the supplied keys. Read-only access hides them. An unknown field, a second YAML document, no owner, a short token or a short password stops first startup. After successful setup even a malformed replacement file is ignored. The test deliberately reuses the data directory.

The same suite stores a log five days in the past and two equal timestamps at the row cap. Expiry removes the old row and the cap keeps the tie. When configured for a day, disk cleanup removes old recording, profile and synthetic files, preserves fresh siblings and ignores files outside those directories. The SQLite compaction fixture disables expiry, inserts two minute histograms, starts the server and checks one hourly row including its count, sum, weight squares and bucket population.

## Client measurements and remote configuration

`tests/client_metrics.py` checks that browser performance logs contribute to histograms once. A client that marks the resource as already aggregated still stores its logs. Unknown vitals and negative route durations contribute no distribution. The test strips a query string, folds an integer path component to `:id`, checks that a user id is absent from the tags and confirms the 60-second long-task clamp. An OTLP delta batch sampled at 0.5 contributes twice the raw count. An explicit retry with the same batch id contributes nothing more. Gauges, cumulative client histograms and invented browser metric names are dropped. A raw body over 64 KiB gets 413. Exemplars retain the selected session and target.

`tests/distributions.py` covers backend histogram buckets and cumulative resets separately. It checks grouping, aliases, units and the difference between an interpolated percentile and the ratio at a threshold. The registry preserves the histogram type when an edit requests a counter.

`tests/sdk.py` checks rule ordering, stale edits, targeting and protobuf responses. An unchanged hash suppresses the document, a missing description requests full state and a matching capture shortens the heartbeat to 60 seconds. Cancelling removes the capture from later polls. `tests/progress.py` sends capture ids in both logs and spans. Duplicates, malformed metadata and oversized lists cannot advance an unrelated capture. A trigger's replay reason is independent of the existence of recording bytes. Repeated identical reasons have the same revision and appear once.

## Dashboard documents and telemetry reads

`tests/documents.py` checks project isolation, revision conflicts and activity history on post-mortems. Dashboard checks exercise templates, assignment, tab and widget order, stars, imports, exports and signed embeds. A failed multi-document import rolls back earlier writes. Shared dashboard requests carry the signed view and expose a restricted source description. `tests/import_preview.py` also covers Grafana conversion and opt-in email previews.

`tests/explore.py` reads the logs, traces and service map of an organization with two projects next to one whose telemetry must never show, and passes on both servers. `tests/details.py`, `tests/visitor.py` and `tests/overview.py` read stored endpoint requests, tasks, distributed traces, session timing, replay segments, event timelines, visitor paths and dashboard summaries. `tests/charts.py` distinguishes a present attribute from a numeric one, checks counts and sums and rejects a missing chart attribute. `tests/ai.py` checks that filtering by one matching tool preserves the other turns of the same conversation. `tests/profiles.py` compares top and cumulative values, flamegraph shape, dimensions and a pprof download imported into another service.

## Additional query cases

`tests/expressions.py` checks instant scalar, string, matrix and vector results, label changes, sorting and top and bottom selection. An absent series preserves equality labels. A timestamp selector returns the sample's timestamp, including when offset. The subquery cases use one-second steps, apply offsets inside the subquery and compare every outer evaluation time. Linear regression is evaluated on actual sample times.

`tests/pipelines.py` uses the separate Go LogQL branch as its reference. A pattern capture can be filtered later in the pipeline. Formatting can read labels and the original line. A rename followed by a keep stage changes which streams merge. The aggregate tests check line bytes, bytes per second, weighted rate after unwrap, grouping and absence. The binary query divides counts from two independently filtered selectors.

## Notifications and operations

`tests/browser.py` runs real Chromium with in-memory page content. The script sees its own configured variable and checks that the backend signing secret and runner secret are absent from its environment. A failed assertion records its test title and produces a PNG that can be read through the project API. This test complements the synthetic runner protocol cases above. With a stand-in for Playwright that never ends, a runner or server that is stopped kills the script, removes its directory and reports no outcome.

`tests/paging.py` covers team and project ownership, schedule overrides, contact method configuration, chains, pages and escalation. `tests/channels.py` checks the link in a locally received message and cancellation after acknowledgement. `tests/sms.py` uses isolated configuration and blocked transport so it can check disabled and unverified methods without sending a real SMS. `tests/alerts.py` uses a local signed webhook for threshold and AI alerts. `tests/slo.py` covers previews and snapshots and distinguishes an edit that preserves history from a change that invalidates the score. `tests/status_pages.py` exercises the public and internal incident histories.

## Credentials, setup, CLI and MCP

`tests/accounts.py` exercises membership, invitation and password reset flows and checks the name confirmation on project deletion. `tests/sso.py` supplies a local identity provider. `tests/device.py` checks the browser approval and authorization-code grants, including failed exchanges. `tests/setup_flow.py` exercises approval, conflict rollback and repeat application. CLI comparisons also verify local setup files, project selection, refresh, writes, dashboards, session and trace details and SDK rules. `tests/mcp.py` exercises stdio and HTTP sessions, tool discovery, a project read, the write-scope check and deletion of a session.

## Object storage, playback and overload

The local S3 fixture captures PUT, GET and DELETE requests and checks the bucket, credential identifier and presence of AWS signatures. It does not validate the signature cryptographically or contact AWS. The seven workflows cover source maps, status logos, AI payloads, recordings, dSYMs, browser artifacts and raw profiles. The profile archive is opt-in. The local expiry pass skips remote stores.

In `tests/upload_queue.py` one worker is blocked in the store, one segment is queued, and a third is discarded. All three requests return success. Only the first two objects reach storage. Zero workers disables uploads. Every S3 request is attempted up to three times when the store cannot be reached or answers 429 or 5xx, like the AWS SDK, within one time limit for all attempts. The reference table is updated only after a successful upload, so a client may see an empty recording immediately after sending it. The queue lives in process memory.

`tests/symbols.py` sends two segments out of order before the exception. Both detail routes return the same clip in index order. An error message resolves by debug ID and a warning keeps its original text. The parent session remains a separate link. A native exception linked to an endpoint yields the same related entity in group and occurrence reads.

## Serving and shutdown

`tests/frontend.py` checks the HTML fallback, JSON-only misses, missing immutable assets, no-cache version file, gzip, custom domain escaping, frame headers, root health and version, redirect query strings, and unauthenticated OAuth and MCP preflights. A local .env supplies missing settings while existing process variables win. The share route uses its own prerendered file. A custom status host redirects other pages to its root.

`tests/http1.py` sends raw bytes. axum on hyper serves HTTP/1.x (`src/server/connection.rs`): any byte in a request target is answered by a handler or with 400, HEAD answers what GET does without the body, long answers are compressed with gzip for clients that accept it, and what is not HTTP is refused before a handler runs. Of a body a handler left unread, up to 256 KB is read before the connection is used again (`src/middleware/body.rs`).

`tests/shutdown.py` occupies one requested port and checks both remaining listeners. A stopped executor can return an interrupted GET to the queue. A POST already dispatched stays claimed to avoid repeating the side effect. A restarted server must not execute it again.

## Distribution and discovery queries

`tests/prom_histogram.py` supplies four minute buckets with 4, 8, 12 and 16 observations. The raw Prometheus response accumulates 4, 12, 24 and 40 at minute ends. Rates extrapolate to the query interval. The test compares counts, sums, fractions, standard deviation, grouped quantiles and the chart response. A chart accepts a numeric reduction and rejects a raw distribution. `tests/prom_metadata.py` checks union across repeated selectors in the URL or form, the 100-selector limit, result truncation warnings, exact or escaped metric names and custom lookback.

`tests/loki_fields.py` checks the separate LogQL branch. Index estimates count matching bodies in bytes. Field detection excludes stream labels, infers numeric types and returns distinct value counts. The reference returns empty detected-label and pattern lists and empty volume results with a stats envelope.

## Replica ownership and shutdown export

`tests/shards.py` starts two processes against the same disposable PostgreSQL and ClickHouse databases. The first worker acquires all 64 SLO leases. With a peer running, the two owners each hold 32. The survivor regains 64 after graceful termination. Both the worker table and the lease table are empty after the second termination. The suite also uses a Go peer. This scenario covers a clean departure. It does not simulate a partition or a host crash.

`tests/self_monitor.py` uses a separate local collector. The server honors the incoming trace ID even with the sampled flag clear. Its own exports and OpAMP polls do not generate request spans. A password reset path contains a placeholder in the stored trace and omits the submitted token. The collector sees received and accepted log counters, the service name and startup logging. `tests/self_export.py` uses the monitored server itself as the collector and shuts it down before the periodic flush. The final request must still reach storage. The listener remains available while the exporter drains, with a five-second wait budget.

`tests/self_monitoring.py` runs one server against an in-test OTLP/HTTP receiver that decodes protobuf. Every export is gzipped protobuf carrying the bearer token. The resource keeps the service name and percent-decoded `OTEL_RESOURCE_ATTRIBUTES` without the malformed entry. Request spans for login, projects, the password-reset `:token` route, OTLP logs, a 400, a 500 and an MCP event stream carry the HTTP server attribute keys. The traceparent's trace and parent are kept, with remote-parent flags. The reset secret appears nowhere, and the stream is marked. The monitoring token's own request is not traced, and the ingest request has no statement spans. The 500 from a dropped table has error status and one exception event of type `Error`. Both say what failed (`listing saved filters: no such table: saved_filters`), and the event's stack is `function()` and path:line pairs. Statement spans are named from their operation and table, carry the `db.*` keys and never show BEGIN or COMMIT. The failing `SELECT saved_filters` has error status and no event. The startup `retention.telemetry` task is a root consumer span with its DELETE statements. The idle prune, outbox and evaluator ticks are absent. The logs include Go's startup lines, a WARN record for an unusable port and no generated bootstrap token. Ingest, admission, outbox, pool and process metrics have Go's units, kinds, temporality and tag keys, and the runtime scope has a byte-sized memory metric.

In the same suite, `ChildSpans` drives the log, span, endpoint, task, issue, session, dashboard, metric, discovery, Loki, Prometheus, organization overview, report and source map requests. It compares every internal span under each request with Go's tree, kept in `tests/self_monitoring_spans.json`: names, nesting, attribute keys, and the values that do not vary (the engine's `EVAL` statement, upload counts, gate capacity). DuckDB and ClickHouse have their own `POST /api/logs` reads. `StoreErrors` drops `saved_filters` and `log_records` under a running server. The failures must read as Go reports them: the handler's context first, then the driver's words (modernc SQLite, lib/pq, or the start of a clickhouse-go message, since each server quotes its own statement). `Runner` runs a `traceway-runner` with `TRACEWAY_RUNNER_MONITORING` against a harness whose Playwright CLI exits at once. Exactly one `browser_run` task must arrive, under the runner's name, with `check_id`, `run_id` and status `down`. The suite runs it with each runner binary present. Both servers and both runners pass on SQLite, DuckDB and PostgreSQL with ClickHouse.

## PromQL resolution

`tests/rollups.py` places 3, 12 and 6 in the same minute. A 30-second step sees 12 then 6. A minute step first sees 7 at the end of the bucket. Marking the series as a counter changes that bucket to 12. Count and sum read every sample, even at a coarse step. Min and max in the same expression read their own extrema. A two-minute range at a minute step has fewer than four buckets and uses the raw values for last_over_time. A five-minute range can use the average. A direct instant selector asks for raw data. Storage retention can override the requested resolution on ClickHouse.

## Command and tool failures

`tests/cli_surface.py` walks both help trees and checks every Go long flag. It compares invalid-option exits and output and runs commands with no operands in a fresh home, except interactive login, logout, setup, MCP and the separately tested version flags. A hidden write action in the read edition reports write_required even when supplied an invalid trailing flag. The comparison also checks the empty profile list and authentication versus argument error precedence. An early optimized build misidentified ordinary read commands as writes. Both debug and release comparisons exercise this behavior.

Where Go exits with 2 and prints nothing (an unknown flag or command, a missing or surplus operand, an unreadable flag value), the Rust CLI prints a `usage_error` with exit code 2 that says what is wrong.

`tests/mcp_inputs.py` compares the complete tools/list response and invalid tool calls against Go for both editions. It exercises missing required properties, unknown properties, type errors at each top-level argument, nullable types, numeric bounds and nested query arrays. These errors are MCP results with isError, whereas an unknown tool produces a JSON-RPC error. No live instance is needed for these checks.

## HTTP deadlines, rate limits and client address

`tests/request_limits.py` holds a partial request body open on three separate connections. A stalled login returns 408, while a stalled native or OTLP upload returns 503 and Retry-After of two seconds. A login above 64 KiB returns 413. With a configured limit of one MiB, a complete 1.5 MiB report is discarded and acknowledged. These tests hold sockets open for about 30 seconds. Login and upload clocks start on reading the body. The guard checks the average transfer rate after 20 seconds unless the body has completed.

The test also checks separate windows for logout (20 per minute), acknowledge reads (30 per minute), acknowledge writes (10 per minute), setup token creation (10 per user per hour) and draft listing (60 per user per minute). HTTP 429 includes the remaining seconds in the body and Retry-After header.

`tests/proxies.py` checks the client address on disk and in session attributes. The default trusted hops are 127.0.0.1 and ::1. A custom list replaces the defaults. Forwarded addresses are checked from right to left until an untrusted hop is found. The address from a configured platform header takes precedence. An invalid network prefix prevents startup. Only configure a trusted header behind a proxy that controls it.

## Original CLI contract tests

`tests/go_contract.py` starts the Go fixture harness, copies both SQLite databases with the SQLite backup API, then starts the Rust server on the copies. It changes harness startup through a temporary Go overlay. It keeps the original test assertions, including the response shape checks, and invokes the Rust CLI. The upstream tests also exercise the Go client and the Go in-process MCP implementation against that server. The HTTP MCP tests exercise the Rust mount. The snapshot test does not exercise Rust initialization of those Go fixtures. The separate fresh-instance tests start on empty stores.

The first run failed nine tests. Among other things, a monitor update must preserve omitted configuration, a channel test must open an actual escalation page, stale post-mortem edits must fail with a conflict, and a tool invocation with null arguments behaves like an empty object. `tests/paging.py` checks that an acknowledged test page still prevents a duplicate. Resolution allows a new test page.

## Trace graphs and recorded sessions

The owner of a distributed exception is the closest promoted span on the parent chain. A span with no matching parent can still appear in the stored root's graph. An exception on it gets its own node if there is no reachable owner. `tests/details.py` checks both in one trace. It also checks that a 257 KiB attribute map is omitted on a graph and on a direct attribute read. Graph status includes the reason and count. Attribute reads enforce a 256 KiB per-span budget and a shared 32 MiB budget in SQL.

`tests/traces.py` constructs a trace with 20,004 spans. The outline includes errors near the end, entry points and the slowest spans up to 20,000, then presents the selection chronologically. It reports both row_limit and most_important. A 241-character database statement preview is clipped to 240. The response includes the HTTP status and omits the full attribute maps.

`tests/progress.py` checks session filtering against a recording trigger, a rule with the same trigger id, a rule without triggers and a deleted or unknown rule. Selection by trigger and rule together is an intersection. A trigger id above 64 bytes is rejected. Search strips surrounding whitespace. Ordinary lists page in the database, then fetch activity and reasons for groups of sessions. Duration ordering still needs the resolved activity of every candidate.

## Expression comparisons

`tests/prom_compare.py` seeds the same gauge and resetting counter on separate Go and Rust servers. Each pair uses the same storage configuration. Each of 198 expressions is requested once at an instant and once over a four-step window. It compares HTTP status and error type on rejection and recursively compares result types, labels, timestamps and values on success. Numeric strings allow a relative tolerance of 1e-12 and an absolute tolerance of 1e-14. Warnings and error messages are outside this comparison. The examples include extended selector boundaries, counter resets, grouped arithmetic, scalar and string results, NaN and infinity, and the disabled experimental syntax.

`tests/log_templates.py` uses known answers from the LogQL branch. It checks templates with argument pipelines, dates and time zones, encoding, arithmetic, conditions, alignment and bounded formatting. A width above 1,000 or a rendered line above 64 KiB keeps the original log with TemplateFormatErr. An unknown function rejects the request. The extraction cases cover JSON object and array paths, unpacking, renamed logfmt values, ANSI color removal, line alternatives, compound label filters and duration and byte conversion before aggregation.

## LogQL stream boundaries

The time range of a stream is inclusive at the start and exclusive at the end. A range aggregation is the other way round: its windows are exclusive at the start and inclusive at the end. The storage predicate uses the second form for both, a strict lower and an inclusive upper bound, after subtracting one nanosecond from both endpoints of a stream. SQLite and ClickHouse compare whole nanoseconds. DuckDB stores microseconds, so its bounds are cut to them.

`tests/log_templates.py` checks seven boundary pairs, including an empty range, and two directions over a 30-minute range. The first search window is five minutes and subsequent windows grow by a factor of four. With five matches and a limit of four, the two directions omit opposite ends of the result. The test compares which events were selected, independent of how the streams are ordered.

## Alert state across restarts

`tests/series.py` sends measurements for three zones, waits for committed notices, restarts the server and sends more measurements. One zone stays above the threshold and its stored cooldown prevents a second notice. One recovers and sends an informational notice. The third breaches for the first time. Each storage configuration also switches between the Go and Rust binaries in both directions when the matching Go binary is available. The original implementation failed this check because the runtimes bound channel and rule JSON differently. SQLite stores the compatible configuration as bytes.

A rule with a very long series label uses the first 16 bytes of the SHA-256 digest in its page key when the complete key would exceed 300 bytes. Renaming a rule preserves an open page. Changing its conditions, disabling it or deleting it resolves the page of a metric or SLO rule and removes the firing state. The page of any other rule, such as one for a monitor, stays open until somebody resolves it, as in Go. State changes and delivery scheduling share a transaction.

`tests/alerts.py` creates 52 breaches in one group. The largest 50 deviations open individual alerts and one summary represents the other two. All 51 notices clear when the series recover. The test reads the outbox on the embedded configurations. A test with backdated firing records checks that a missing series closes after an hour only when another series reports. A shorter silence stays open. Reporting again resets the silence timer. A separate test checks both SLO rules over a 50% success rate and 95% target. The long and short windows both burn at 10 times the budgeted error rate. Disabling the objective sends two informational recoveries.

## Successful CLI and MCP calls

`tests/mcp_reads.py` invokes the 45 read tools through both stdio implementations against one seeded server. It compares structured results, treating the end of the rolling on-call search window as a relative timestamp with a two-second tolerance. A separate call discovers tag values. The test originally found extra fields in log and endpoint rows, a misplaced top-level session ID, a missing null spans field, and a discovery call that ignored the requested tag.

`tests/mcp_writes.py` runs the other 51 tools against separate disposable installations. It compares returned keys and selected values, then reads back post-mortem text, disabled and deleted SDK rules, the token listing, the page count and deleted monitors. A loopback proxy keeps SMS offline. The code used by the verification tool comes from the test outbox. The SDK rule update sends the caller's revision to the server and reorder uses PUT. The acknowledgement, resolution, archive and rule mutation results include the same status fields as the Go tools. These checks cover one successful sequence per tool. They do not compare every optional argument or the entire notification history.

`tests/cli_tables.py` compares terminal output as text for 25 invocations, including a blank event body, dates and durations, a missing search result, grouped and ungrouped issues, trace and session details, and empty lists. Two further table calls ignore --fields just as Go does. Five JSON calls check field selection on plain lists, the data wrapper, a null data value and an object with a different wrapper. When a shortened exception hash misses a direct lookup, 4 to 15 hexadecimal characters trigger a case-insensitive search of the most recent 30 days, up to 10 pages of 100 groups including archived groups. Exactly one match retries the detail lookup with the full hash. Multiple matches are an ambiguity error. A full-length miss never starts a prefix search.

`tests/cli.py` creates a team through the write CLI, assigns the project and user, creates a UTC schedule and verifies the override through a read CLI timeline. The test checks the current on-call user, policy, contact method, notification chain, notification history and SLO preview and series, then reads the lists after deletion. Both CLI builds run this workflow against each server.

`tests/cli_positive.py` runs the CLI scenarios again with the write edition selected for shared commands. It records only the matched command path after an expected success. Setup counts after the approval and local file checks, and MCP counts after the stdio suite. It tests profile switching, AI detail, notification channel and contact tests, SMS verification with a loopback proxy, Run now on a paused check and all offline validator families. A command absent from the successful set fails the run. The inventory excludes shell completion and generated help.

## Concurrent log ingestion

Uploads that only add rows are stored in groups. What arrives while a group is being stored waits, and the next group takes all of it along, up to 20,000 rows: in one transaction, or on ClickHouse in one insert per table for uploads under 1,000 rows. In the embedded stores the first of a group also waits up to 10 ms for uploads the server is still reading. ClickHouse stores up to three groups per table at the same time: the next one starts beside those under way once 5,000 rows wait. An upload that is alone starts at once, and each is answered when its own rows are stored. If the embedded store refuses a group for what is in it, nothing of it is stored, and its uploads are stored one by one, so none fails for the rows of another. ClickHouse may have stored a part of an insert that it refuses, so there everybody in the group gets the failure; only a group that would touch too many partitions, which is found before anything is sent, is stored one by one. Whoever waited two seconds for the group before it is stored next to it, so a store that hangs on one insert does not hold up the others. The unit tests of `src/db/together.rs` and `src/db/remote/clickhouse/line.rs` hold this.

The rows of a ClickHouse group are sent as one `Native` block, because the server goes through every column of each block. An upload stays a block of its own when it has 1,000 rows or 256 KB of them, or when it has a null in a column where the others have none. No thread waits for ClickHouse meanwhile, and uploads are read by as many threads as there are CPUs (`src/readers.rs`).

On a replicated ClickHouse table a repeated insert of the same block is dropped. An upload that was grouped and is sent again by its client is another block, so it is stored a second time, as with async inserts in Go. The span reader leaves out such copies.

What an upload needs to know of its project is read at most once a second. For ten seconds after a change of a project on the same server it is read every time, so the change counts at once. One on another server on the same PostgreSQL counts within a second.

An insert into ClickHouse leaves out the skip indexes of its part (`materialize_skip_indexes_on_insert=0`, for servers that have the setting). The merge that soon follows builds them. Until then a search reads the whole of such a part. The views that keep the metric rollups are filled at the same time (`parallel_view_processing=1`).

DuckDB creates at most four additional connections at startup, capped by available parallelism. A plain batch can use one independently of reads. ClickHouse is asked over HTTP by as many requests at a time as Go's connection pool allows: 64, or what an embedding application sets while async inserts are on. A request waits up to 10 seconds for its turn. A nonempty event name or an event.name attribute on any record keeps the entire batch on the shared connection so session and issue changes stay ordered. The standard tests require all 64 batches in the 16-writer check to commit, with exactly 256 distinct bodies each. The saturation runs keep checking readback while allowing explicit retryable rejections. See [the load report](LOAD.md) for the differences between refusals, transport errors and lost acknowledgements.
