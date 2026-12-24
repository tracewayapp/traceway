use super::*;
use crate::unwind::Lock;
use base64::{Engine, engine::general_purpose::STANDARD};
use lz4_flex::frame::{FrameDecoder, FrameEncoder};
use opentelemetry_proto::tonic::trace::v1::{ResourceSpans, ScopeSpans, Span};
use prost::Message;
use reqwest::{
    blocking::{Client, RequestBuilder, Response},
    header::{ACCEPT_ENCODING, CONTENT_ENCODING},
};
use serde::{
    Deserialize, Deserializer,
    de::{
        MapAccess, SeqAccess, Visitor,
        value::{MapAccessDeserializer, SeqAccessDeserializer},
    },
};
use serde_json::Value as Json;
use std::{
    cell::RefCell,
    collections::{BTreeMap, HashSet},
    io::{BufRead, BufReader, Read, Write},
    sync::Mutex,
    time::Duration,
};

// An insert of a few rows is not worth compressing. clickhouse-go compresses with LZ4 too.
const COMPRESSED_FROM: usize = 4 << 10;

// ClickHouse's default max_partitions_per_insert_block. Async inserts are checked per flush, which mixes
// requests, so they switch that check off and every insert is held to it here instead (Go's chdb.SendBatch).
const MAX_PARTITIONS_PER_INSERT: usize = 100;
const ASYNC_INSERT: &[(&str, &str)] = &[
    ("async_insert", "1"),
    ("wait_for_async_insert", "1"),
    ("throw_on_max_partitions_per_insert_block", "0"),
    ("async_insert_busy_timeout_ms", "200"),
];

// Errors worth a retry carry this prefix, so ingest answers them with 503 and Retry-After (Go's
// IsTransientStorageError with transientClickHouseCodes and chdb.IsConnError).
const READ_LIMIT: u64 = 60;
const CONNECTIONS: usize = 64;
// clickhouse-go's ReadTimeout.
const READ_TIMEOUT: Duration = Duration::from_secs(300);
pub const TRANSIENT: &str = "clickhouse unavailable";
const TRANSIENT_CODES: &[i32] = &[
    159, 160, 164, 202, 203, 209, 210, 236, 241, 242, 243, 252, 319, 394, 425, 999,
];

fn exception_code(header: Option<&str>, message: &str) -> Option<i32> {
    header
        .or_else(|| {
            let rest = &message[message.find("Code: ")? + 6..];
            rest.split(|c: char| !c.is_ascii_digit()).next()
        })?
        .trim()
        .parse()
        .ok()
}

fn transient_exception(code: Option<i32>, message: &str) -> bool {
    // 252 is also raised for one insert spanning too many partitions, which no retry can fix.
    code.is_some_and(|code| {
        TRANSIENT_CODES.contains(&code)
            && !(code == 252 && message.contains("partitions for single INSERT block"))
    })
}

// A server before 25 may have written the column names by then and puts the exception in a row
// after them, in the format of the answer.
fn exception_text(answer: &str) -> String {
    answer
        .trim_end()
        .rsplit('\n')
        .next()
        .filter(|last| last.starts_with('['))
        .and_then(|last| serde_json::from_str::<Vec<String>>(last).ok())
        .and_then(|row| row.into_iter().next())
        .unwrap_or_else(|| answer.to_owned())
}

// clickhouse-go words a server exception as "code: <n>, message: <message>", the message
// without the HTTP interface's "DB::Exception: " and its "(NAME) (version ...)" tail.
fn go_exception(raw: &str) -> String {
    let raw = raw.trim();
    let Some((code, rest)) = raw
        .strip_prefix("Code: ")
        .and_then(|r| r.split_once(". "))
        .filter(|(c, _)| c.parse::<i64>().is_ok())
    else {
        return raw.to_owned();
    };
    let rest = rest.strip_prefix("DB::Exception: ").unwrap_or(rest);
    let rest = match rest.rfind(" (version ") {
        Some(i) if rest.ends_with(')') => &rest[..i],
        _ => rest,
    };
    let rest = match rest.rfind(". (") {
        Some(i)
            if rest.ends_with(')')
                && rest[i + 3..rest.len() - 1]
                    .bytes()
                    .all(|b| b.is_ascii_uppercase() || b == b'_') =>
        {
            &rest[..i]
        }
        _ => rest,
    };
    format!("code: {code}, message: {rest}")
}

fn unavailable(e: impl std::fmt::Display) -> Error {
    failure(format!("{TRANSIENT}: {e}"))
}

/// An insert that found nobody listening is tried again, as often as Go's chdb.RetryOnConn does: a restart
/// or a failover is over in a moment. Once connected the rows may have arrived, and are not sent twice.
fn send(request: RequestBuilder, insert: bool) -> reqwest::Result<Response> {
    for pause in [50, 100] {
        let Some(attempt) = request.try_clone().filter(|_| insert) else {
            break;
        };
        match attempt.send() {
            Err(e) if e.is_connect() && !e.is_timeout() => {
                std::thread::sleep(Duration::from_millis(pause))
            }
            answer => return answer,
        }
    }
    request.send()
}

fn async_insert() -> bool {
    // Go's strconv.ParseBool.
    let set = |name| match setting(name, "").as_str() {
        "1" | "t" | "T" | "TRUE" | "true" | "True" => Some(true),
        "0" | "f" | "F" | "FALSE" | "false" | "False" => Some(false),
        _ => None,
    };
    // The second is Go's chdb.AsyncInsertDefault, which an embedding application sets in its code.
    static ON: std::sync::OnceLock<bool> = std::sync::OnceLock::new();
    *ON.get_or_init(|| {
        set("CH_ASYNC_INSERT")
            .or_else(|| set("CH_ASYNC_INSERT_DEFAULT"))
            .or_else(crate::ext::async_insert_default)
            .unwrap_or_default()
    })
}

/// Go's connection pool: an HTTP client opens as many connections as it is asked for, so what is in
/// flight is counted here. A statement waits as long for its turn as Go does for a connection.
struct Slots {
    size: usize,
    used: std::sync::Mutex<usize>,
    freed: std::sync::Condvar,
}
thread_local! {
    /// The results this thread is still reading. ClickHouse has finished those statements
    /// (wait_end_of_query), so a thread runs one at a time and one turn is enough for it: waiting for a
    /// second while holding the first, enough threads would wait for each other.
    static READING: std::cell::Cell<usize> = const { std::cell::Cell::new(0) };
}
/// Stays on the thread that took it.
struct Slot(&'static Slots, std::marker::PhantomData<*const ()>);
impl Slots {
    const PATIENCE: Duration = Duration::from_secs(10);

    fn new(size: usize) -> Self {
        Self {
            size,
            used: Default::default(),
            freed: Default::default(),
        }
    }
    fn shared() -> &'static Self {
        static SLOTS: std::sync::OnceLock<Slots> = std::sync::OnceLock::new();
        SLOTS.get_or_init(|| {
            Self::new(if async_insert() {
                crate::ext::async_insert_connections().map_or(CONNECTIONS, |n| n.max(CONNECTIONS))
            } else {
                CONNECTIONS
            })
        })
    }
    fn acquire(&'static self, patience: Duration) -> Option<Slot> {
        if READING.get() == 0 {
            self.wait(patience)?;
        }
        READING.set(READING.get() + 1);
        Some(Slot(self, std::marker::PhantomData))
    }
    fn wait(&self, patience: Duration) -> Option<()> {
        let used = self.used.guard();
        let (mut used, waited) = self
            .freed
            .wait_timeout_while(used, patience, |used| *used >= self.size)
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        if waited.timed_out() {
            return None;
        }
        *used += 1;
        Some(())
    }
}
impl Drop for Slot {
    fn drop(&mut self) {
        READING.set(READING.get() - 1);
        if READING.get() == 0 {
            *self.0.used.guard() -= 1;
            self.0.freed.notify_one();
        }
    }
}

// The HTTP interface of the server Go reaches over the native protocol: 8123, or 8443 with TLS. Like Go,
// TLS is on unless CLICKHOUSE_TLS is "false".
fn http_url(explicit: &str, server: &str, tls: &str) -> String {
    if !explicit.is_empty() {
        return explicit.into();
    }
    let server = if server.is_empty() {
        "localhost:9000"
    } else {
        server
    };
    let host = match server.rsplit_once(':') {
        Some((host, port)) if port.bytes().all(|b| b.is_ascii_digit()) => host,
        _ => server,
    };
    if tls == "false" {
        format!("http://{host}:8123")
    } else {
        format!("https://{host}:8443")
    }
}

// The partition a row lands in, for the tables whose times come from clients (Go's partitions.go).
fn partition_column(table: &str) -> Option<(&'static str, bool)> {
    Some(match table.trim().strip_prefix("INSERT INTO ")?.trim() {
        "ai_traces_v2" | "endpoints_v2" | "exceptions_v2" | "spans_v2" | "tasks_v2"
        | "metric_histograms" | "metric_points" | "profiles" | "session_recordings" => {
            ("recorded_at", false)
        }
        "metric_exemplars" => ("recorded_at", true),
        "log_records" => ("timestamp", false),
        "profiling_samples" => ("start_time", false),
        "sessions" => ("started_at", false),
        _ => return None,
    })
}
fn partition_value(table: &str, fields: &[&str], args: &[Value]) -> Option<(String, bool)> {
    let (column, monthly) = partition_column(table)?;
    match args.get(fields.iter().position(|f| *f == column)?)? {
        Value::Text(s) => Some((s.clone(), monthly)),
        _ => None,
    }
}
fn partition_key(value: &Option<(String, bool)>) -> Option<i64> {
    use chrono::Datelike;
    let (text, monthly) = value.as_ref()?;
    let date = chrono::DateTime::parse_from_rfc3339(text)
        .map(|t| t.with_timezone(&chrono::Utc).date_naive())
        .ok()
        .or_else(|| chrono::NaiveDate::parse_from_str(text.get(..10)?, "%Y-%m-%d").ok())?;
    let day = if *monthly { 0 } else { date.day() as i64 };
    Some(date.year() as i64 * 10000 + date.month() as i64 * 100 + day)
}

pub struct Store {
    client: Client,
    url: String,
    user: String,
    password: String,
    database: String,
    batches: RefCell<Option<BTreeMap<String, Vec<u8>>>>,
    partitions: RefCell<BTreeMap<String, HashSet<i64>>>,
    // When its reads must be done, if whoever asked said so.
    until: std::cell::Cell<Option<std::time::Instant>>,
}
impl Store {
    pub fn limit(&self, until: std::time::Instant) {
        self.until.set(Some(until));
    }
    /// The seconds the next read may take: what Go's connection gives one, or what is left.
    fn left(&self) -> Result<u64> {
        let Some(until) = self.until.get() else {
            return Ok(READ_LIMIT);
        };
        let left = until.saturating_duration_since(std::time::Instant::now());
        if left.is_zero() {
            return Err(failure("context deadline exceeded"));
        }
        Ok((left.as_millis() as u64)
            .div_ceil(1000)
            .clamp(1, READ_LIMIT))
    }
    pub fn writer(&self) -> Self {
        Self {
            client: self.client.clone(),
            url: self.url.clone(),
            user: self.user.clone(),
            password: self.password.clone(),
            database: self.database.clone(),
            batches: RefCell::default(),
            partitions: RefCell::default(),
            until: std::cell::Cell::default(),
        }
    }

    pub fn connect() -> anyhow::Result<Self> {
        let url = http_url(
            &setting("CLICKHOUSE_HTTP_URL", ""),
            &setting("CLICKHOUSE_SERVER", ""),
            &setting("CLICKHOUSE_TLS", ""),
        );
        if setting("CLICKHOUSE_HTTP_URL", "").is_empty() {
            eprintln!(
                "ClickHouse: using the HTTP interface at {url}, derived from CLICKHOUSE_SERVER and CLICKHOUSE_TLS; set CLICKHOUSE_HTTP_URL to override"
            );
        }
        let db = Self {
            // The database is reached directly, never through a proxy.
            client: Client::builder()
                .no_proxy()
                .redirect(reqwest::redirect::Policy::none())
                .connect_timeout(Duration::from_secs(10))
                // Shorter than ClickHouse keeps an idle connection (10 seconds in older versions), so
                // an insert is never written to one the server has just closed.
                .pool_idle_timeout(Duration::from_secs(5))
                .build()?,
            url,
            user: setting("CLICKHOUSE_USERNAME", "default"),
            password: setting("CLICKHOUSE_PASSWORD", ""),
            // Unset is the user's default database, as it is for clickhouse-go.
            database: setting("CLICKHOUSE_DATABASE", ""),
            batches: RefCell::default(),
            partitions: RefCell::default(),
            until: std::cell::Cell::default(),
        };
        Ok(db)
    }
    pub fn preflight(&self, upgrade: bool) -> anyhow::Result<i64> {
        if self.query(
            "SELECT name FROM system.tables WHERE database=currentDatabase() AND name='schema_migrations'",
            vec![],
        )?.is_empty() {
            return Ok(0);
        }
        let current = self.query(
            "SELECT version,dirty FROM schema_migrations ORDER BY sequence DESC LIMIT 1",
            vec![],
        )?;
        let mut applied = 0;
        if let Some(row) = current.first() {
            anyhow::ensure!(!row.get::<_, bool>(1)?, "ClickHouse migrations are dirty");
            applied = row.get(0)?;
        }
        migration_target("ClickHouse", crate::CH, applied, upgrade)?;
        Ok(applied)
    }
    pub fn migrate(&self, applied: i64) -> anyhow::Result<()> {
        let db = self;
        if applied == 0 {
            db.send("CREATE TABLE IF NOT EXISTS schema_migrations(version Int64, dirty UInt8, sequence UInt64) ENGINE=MergeTree ORDER BY sequence",vec![])?;
        }
        for &(name, sql) in crate::CH {
            let version = migration_version(name)?;
            if version <= applied {
                continue;
            }
            for dirty in [1, 0] {
                db.send(
                    &format!(
                        "INSERT INTO schema_migrations VALUES ({version},{dirty},{})",
                        chrono::Utc::now().timestamp_nanos_opt().unwrap()
                    ),
                    vec![],
                )?;
                if dirty == 1 {
                    db.send(sql, vec![])
                        .map_err(|e| anyhow::anyhow!("{name}: {e}"))?;
                }
            }
        }
        Ok(())
    }
    fn send(&self, sql: &str, data: Vec<u8>) -> Result<()> {
        self.request(sql, data, &[]).and_then(Self::done)
    }
    /// A statement without a result answers with nothing. An exception the server met after it had sent
    /// its status is in the body of a 200.
    fn done((response, _slot): (Response, Slot)) -> Result<()> {
        let mut raw = Vec::new();
        decoded(response)
            .take(1 << 20)
            .read_to_end(&mut raw)
            .map_err(unavailable)?;
        let raw = String::from_utf8_lossy(&raw);
        if raw.contains("DB::Exception") {
            return Err(Self::exception(None, 200, &raw));
        }
        Ok(())
    }
    fn exception(header: Option<&str>, status: u16, raw: &str) -> Error {
        let raw = exception_text(raw);
        let code = exception_code(header, &raw);
        let transient = transient_exception(code, &raw)
            || (code.is_none() && matches!(status, 429 | 502 | 503 | 504));
        let msg = go_exception(&raw).chars().take(400).collect::<String>();
        if transient {
            unavailable(msg)
        } else {
            failure(msg)
        }
    }
    pub fn command(&self, sql: &str) -> Result<()> {
        self.send(sql, vec![])
    }
    pub fn query_command(&self, sql: &str, args: Vec<Value>) -> Result<()> {
        let (sql, params) = bind(sql, &args)?;
        self.request(&sql, vec![], &params).and_then(Self::done)
    }
    fn request(
        &self,
        sql: &str,
        data: Vec<u8>,
        params: &[(String, String)],
    ) -> Result<(Response, Slot)> {
        let rows = if data.is_empty() {
            0
        } else {
            data.iter().filter(|b| **b == b'\n').count().max(1)
        };
        let database = crate::monitoring::sql::Database {
            system: "clickhouse",
            name: self.database.clone().into(),
        };
        crate::monitoring::sql::traced(&database, sql, rows, || {
            let until = self.until.get();
            let left = |most: Duration| {
                until.map_or(most, |until| {
                    most.min(until.saturating_duration_since(std::time::Instant::now()))
                })
            };
            let ended = |e: Error| {
                if until.is_some() && left(Duration::MAX).is_zero() {
                    failure("context deadline exceeded")
                } else {
                    e
                }
            };
            let slot = Slots::shared()
                .acquire(left(Slots::PATIENCE))
                .ok_or_else(|| ended(unavailable("every connection stayed in use")))?;
            let response = self
                .send_request(sql, data, params, left(READ_TIMEOUT))
                .map_err(ended)?;
            Ok((response, slot))
        })
    }
    fn send_request(
        &self,
        sql: &str,
        mut data: Vec<u8>,
        params: &[(String, String)],
        timeout: Duration,
    ) -> Result<Response> {
        let mut request = self
            .client
            .post(&self.url)
            .timeout(timeout)
            .query(params)
            .basic_auth(&self.user, Some(&self.password))
            .header(ACCEPT_ENCODING, "lz4")
            .query(&[
                ("date_time_input_format", "best_effort"),
                ("output_format_json_quote_64bit_integers", "0"),
                ("output_format_json_validate_utf8", "1"),
                ("session_timezone", "UTC"),
                ("wait_end_of_query", "1"),
                ("enable_http_compression", "1"),
            ]);
        if !self.database.is_empty() {
            request = request.query(&[("database", &self.database)]);
        }
        let insert = !data.is_empty();
        if !insert {
            data = sql.as_bytes().to_vec()
        } else {
            request = request.query(&[("query", sql)]);
            if async_insert() {
                request = request.query(ASYNC_INSERT);
            }
            if data.len() > COMPRESSED_FROM {
                let mut packed = FrameEncoder::new(Vec::with_capacity(data.len() / 4));
                packed.write_all(&data).map_err(failure)?;
                data = packed.finish().map_err(failure)?;
                request = request.header(CONTENT_ENCODING, "lz4");
            }
        }
        let response = send(request.body(data), insert).map_err(unavailable)?;
        let status = response.status();
        let header = response
            .headers()
            .get("x-clickhouse-exception-code")
            .and_then(|v| v.to_str().ok())
            .map(String::from);
        if !status.is_success() || header.is_some() {
            let mut raw = Vec::new();
            decoded(response)
                .take(1 << 20)
                .read_to_end(&mut raw)
                .map_err(unavailable)?;
            return Err(Self::exception(
                header.as_deref(),
                status.as_u16(),
                &String::from_utf8_lossy(&raw),
            ));
        }
        Ok(response)
    }
    pub fn begin(&self) {
        *self.batches.borrow_mut() = Some(BTreeMap::new())
    }
    pub fn discard(&self) {
        self.batches.take();
        self.partitions.take();
    }
    /// Writes one table's rows ahead of the others, which a failure then leaves unwritten.
    pub fn flush_table(&self, table: &str) -> Result<()> {
        let insert = format!("INSERT INTO {table}(");
        let mut batches = self.batches.borrow_mut();
        let rows = batches
            .iter_mut()
            .flat_map(|b| b.extract_if(.., |sql, _| sql.starts_with(&insert)));
        let rows = rows.collect::<Vec<_>>();
        drop(batches);
        rows.into_iter()
            .try_for_each(|(sql, rows)| self.send(&sql, rows).map(drop))
    }
    pub fn flush(&self) -> Result<()> {
        self.partitions.take();
        let tables = self.batches.take().unwrap_or_default();
        let tables = tables
            .into_iter()
            .map(|table| Mutex::new(Some(table)))
            .collect::<Vec<_>>();
        let Some((first, others)) = tables.split_first() else {
            return Ok(());
        };
        let write = |db: &Self, table: &Mutex<Option<(String, Vec<u8>)>>| {
            let Some((sql, rows)) = table.guard().take() else {
                return Ok(());
            };
            db.send(&sql, rows)
        };
        // Each table waits for its own async insert flush, so they are written at the same time.
        std::thread::scope(|scope| {
            let threads = others
                .iter()
                .map(|table| {
                    let db = self.writer();
                    std::thread::Builder::new()
                        .stack_size(2 << 20)
                        .spawn_scoped(scope, move || write(&db, table))
                })
                .collect::<Vec<_>>();
            let mut result = write(self, first);
            for (thread, table) in threads.into_iter().zip(others) {
                let written = match thread.map(std::thread::ScopedJoinHandle::join) {
                    Ok(Ok(written)) => written,
                    Ok(Err(panic)) => std::panic::resume_unwind(panic),
                    // The system gives no more threads.
                    Err(_) => write(self, table),
                };
                result = result.and(written);
            }
            result
        })
    }
    pub fn execute(&self, sql: &str, mut args: Vec<Value>) -> Result<usize> {
        if sql.starts_with("DELETE FROM ") {
            self.query_command(sql, args)?;
            return Ok(0);
        }
        let (table, fields) = sql
            .split_once('(')
            .ok_or_else(|| failure("missing insert columns"))?;
        let table = table.replace("INSERT OR REPLACE", "INSERT");
        let fields = fields
            .split_once(')')
            .ok_or_else(|| failure("missing columns"))?
            .0;
        let mut fields: Vec<_> = fields.split(',').map(str::trim).collect();
        if fields.last() == Some(&"otlp") {
            fields.pop();
            let Some(Value::Blob(blob)) = args.pop() else {
                return Err(failure("missing OTLP bytes"));
            };
            let mut resource = ResourceSpans::decode(&*blob).map_err(failure)?;
            let mut scope = resource
                .scope_spans
                .pop()
                .ok_or_else(|| failure("missing scope"))?;
            let span = scope.spans.pop().ok_or_else(|| failure("missing span"))?;
            fields.extend(["resource_pb", "scope_pb", "span_pb"]);
            args.extend(
                [
                    resource.encode_to_vec(),
                    scope.encode_to_vec(),
                    span.encode_to_vec(),
                ]
                .map(Value::Blob),
            );
        }
        if fields.len() != args.len() {
            return Err(failure(format!("bad column count in {table}")));
        }
        let values = partition_value(&table, &fields, &args);
        let query = format!("{table}({}) FORMAT TabSeparated", fields.join(","));
        let mut row = vec![];
        for (i, (field, v)) in fields.iter().zip(args).enumerate() {
            if i > 0 {
                row.push(b'\t')
            }
            match v {
                Value::Null => row.extend(b"\\N"),
                Value::Integer(n) if *field == "stack_hash" => write!(row, "{}", n as u64).unwrap(),
                Value::Text(s) if *field == "stack" => {
                    let values: Vec<String> = serde_json::from_str(&s).map_err(failure)?;
                    row.push(b'[');
                    for (i, v) in values.iter().enumerate() {
                        if i > 0 {
                            row.push(b',')
                        }
                        row.push(39);
                        escaped(&mut row, v.as_bytes());
                        row.push(39);
                    }
                    row.push(b']');
                }
                Value::Integer(n) => write!(row, "{n}").unwrap(),
                Value::Real(x) => write!(row, "{x}").unwrap(),
                Value::Blob(b) => escaped(&mut row, &b),
                Value::Text(s)
                    if (table.trim_end() == "INSERT INTO sessions" && *field == "attributes")
                        || matches!(
                            *field,
                            "tags"
                                | "dims"
                                | "labels"
                                | "resource_attributes"
                                | "log_attributes"
                                | "scope_attributes"
                                | "span_attributes"
                        ) =>
                {
                    let map: BTreeMap<String, String> =
                        serde_json::from_str(&s).map_err(failure)?;
                    row.push(b'{');
                    for (i, (k, v)) in map.iter().enumerate() {
                        if i > 0 {
                            row.push(b',')
                        }
                        row.push(b'\'');
                        escaped(&mut row, k.as_bytes());
                        row.extend(b"':'");
                        escaped(&mut row, v.as_bytes());
                        row.push(b'\'');
                    }
                    row.push(b'}');
                }
                Value::Text(s) => escaped(&mut row, s.as_bytes()),
            }
        }
        row.push(b'\n');
        if let Some(b) = self.batches.borrow_mut().as_mut() {
            if let Some(key) = partition_key(&values) {
                let mut seen = self.partitions.borrow_mut();
                let seen = seen.entry(query.clone()).or_default();
                if !seen.contains(&key) && seen.len() >= MAX_PARTITIONS_PER_INSERT {
                    return Err(failure(format!(
                        "one insert would write rows into more than {MAX_PARTITIONS_PER_INSERT} partitions"
                    )));
                }
                seen.insert(key);
            }
            b.entry(query).or_default().extend(row)
        } else {
            self.send(&query, row)?;
        }
        Ok(1)
    }
    pub fn query(&self, sql: &str, args: Vec<Value>) -> Result<Vec<Row>> {
        let mut stream = self.stream(sql, args, None)?;
        let mut rows = vec![];
        while let Some(row) = stream.next()? {
            rows.push(row);
        }
        Ok(rows)
    }
    /// A read of the server, held to its limit.
    pub fn read(&self, sql: &str, args: Vec<Value>) -> Result<Stream> {
        // Nobody waits for the rest of a page whose reader hung up.
        if crate::http::scope::abandoned() {
            return Err(failure("context canceled"));
        }
        self.stream(sql, args, Some(self.left()?))
    }
    // The server answers once the whole result is there (wait_end_of_query), so an error is a status
    // and never the end of a result; it is then decoded a row at a time.
    fn stream(&self, sql: &str, args: Vec<Value>, limit: Option<u64>) -> Result<Stream> {
        let sql=sql.replace("SELECT otlp FROM","SELECT base64Encode(resource_pb),base64Encode(scope_pb),base64Encode(span_pb) FROM")
            .replace("otlp DESC","span_version DESC").replace("instr(","position(");
        let otlp = sql.starts_with("SELECT base64Encode(resource_pb)");
        let (sql, mut params) = bind(&sql, &args)?;
        if let Some(limit) = limit {
            params.push(("max_execution_time".into(), limit.to_string()));
        }
        let sql = format!("{sql} FORMAT JSONCompactEachRowWithNames");
        let (response, slot) = self.request(&sql, vec![], &params)?;
        let mut stream = Stream {
            _slot: slot,
            source: BufReader::with_capacity(64 << 10, decoded(response)),
            line: vec![],
            names: Arc::default(),
            otlp,
        };
        if !stream.fill()? {
            return Err(failure("missing metadata"));
        }
        stream.names = Arc::new(serde_json::from_slice(&stream.line).map_err(failure)?);
        Ok(stream)
    }
}

fn decoded(response: Response) -> Box<dyn Read + Send> {
    if response
        .headers()
        .get(CONTENT_ENCODING)
        .is_some_and(|v| v == "lz4")
    {
        Box::new(FrameDecoder::new(response))
    } else {
        Box::new(response)
    }
}

pub struct Stream {
    _slot: Slot,
    source: BufReader<Box<dyn Read + Send>>,
    line: Vec<u8>,
    names: Arc<Vec<String>>,
    otlp: bool,
}
impl Stream {
    fn fill(&mut self) -> Result<bool> {
        self.line.clear();
        self.source
            .read_until(b'\n', &mut self.line)
            .map_err(unavailable)?;
        Ok(!self.line.is_empty())
    }
    pub fn next(&mut self) -> Result<Option<Row>> {
        if !self.fill()? {
            return Ok(None);
        }
        let mut values = serde_json::from_slice::<Vec<Cell>>(&self.line)
            .map_err(failure)?
            .into_iter()
            .map(|c| c.0)
            .collect::<Vec<_>>();
        if self.otlp {
            let part = |i: usize| match values.get(i) {
                Some(Value::Text(s)) => STANDARD.decode(s).map_err(failure),
                _ => Err(failure("invalid row")),
            };
            let mut resource = ResourceSpans::decode(&*part(0)?).map_err(failure)?;
            let mut scope = ScopeSpans::decode(&*part(1)?).map_err(failure)?;
            scope.spans.push(Span::decode(&*part(2)?).map_err(failure)?);
            resource.scope_spans.push(scope);
            values = vec![Value::Blob(resource.encode_to_vec())];
        }
        Ok(Some(Row {
            names: self.names.clone(),
            values,
        }))
    }
}

/// One value of a row, read without building a JSON tree of the result.
struct Cell(Value);
impl<'de> Deserialize<'de> for Cell {
    fn deserialize<D: Deserializer<'de>>(d: D) -> std::result::Result<Self, D::Error> {
        struct Read;
        impl<'de> Visitor<'de> for Read {
            type Value = Cell;
            fn expecting(&self, f: &mut std::fmt::Formatter) -> std::fmt::Result {
                f.write_str("a value")
            }
            fn visit_unit<E>(self) -> std::result::Result<Cell, E> {
                Ok(Cell(Value::Null))
            }
            fn visit_bool<E>(self, v: bool) -> std::result::Result<Cell, E> {
                Ok(Cell(Value::Integer(v.into())))
            }
            fn visit_i64<E>(self, v: i64) -> std::result::Result<Cell, E> {
                Ok(Cell(Value::Integer(v)))
            }
            fn visit_u64<E>(self, v: u64) -> std::result::Result<Cell, E> {
                Ok(Cell(
                    i64::try_from(v).map_or(Value::Real(v as f64), Value::Integer),
                ))
            }
            fn visit_f64<E>(self, v: f64) -> std::result::Result<Cell, E> {
                Ok(Cell(Value::Real(v)))
            }
            fn visit_str<E>(self, v: &str) -> std::result::Result<Cell, E> {
                Ok(Cell(Value::Text(v.into())))
            }
            fn visit_string<E>(self, v: String) -> std::result::Result<Cell, E> {
                Ok(Cell(Value::Text(v)))
            }
            fn visit_seq<A: SeqAccess<'de>>(self, seq: A) -> std::result::Result<Cell, A::Error> {
                nested(SeqAccessDeserializer::new(seq))
            }
            fn visit_map<A: MapAccess<'de>>(self, map: A) -> std::result::Result<Cell, A::Error> {
                nested(MapAccessDeserializer::new(map))
            }
        }
        d.deserialize_any(Read)
    }
}
fn nested<'de, D: Deserializer<'de>>(d: D) -> std::result::Result<Cell, D::Error> {
    Ok(Cell(Value::Text(Json::deserialize(d)?.to_string())))
}
fn escaped(buf: &mut Vec<u8>, s: &[u8]) {
    for &b in s {
        match b {
            0 => buf.extend(b"\\0"),
            b'\t' => buf.extend(b"\\t"),
            b'\n' => buf.extend(b"\\n"),
            b'\r' => buf.extend(b"\\r"),
            b'\\' | b'\'' => buf.extend([b'\\', b]),
            _ => buf.push(b),
        }
    }
}
type BoundQuery = (String, Vec<(String, String)>);
/// A time bound within what `DateTime` holds, as Go's `toDateTime` saturates it: a body without `fromDate` asks from
/// year 1, which nine decimals cannot hold.
fn saturated(time: &str) -> &str {
    match time.as_bytes() {
        [b'0'..=b'9', ..] if time < "1970" => "1970-01-01T00:00:00Z",
        [b'0'..=b'9', ..] if time > "2106-02-07" => "2106-02-07T06:28:15Z",
        _ => time,
    }
}
fn bind(sql: &str, args: &[Value]) -> Result<BoundQuery> {
    static TIME: std::sync::LazyLock<regex::Regex> = std::sync::LazyLock::new(|| {
        regex::Regex::new(r"(?:recorded_at|bucket_start|fired_at|timestamp|started_at|ended_at|start_time|end_time)(?:[<>]?=|[<>]| BETWEEN (?:\?[0-9]* AND )?)$").unwrap()
    });
    // telemetry::json_string and its like: the key is a JSON path parameter.
    static KEY: std::sync::LazyLock<regex::Regex> = std::sync::LazyLock::new(|| {
        regex::Regex::new(r"map(?:ValueOrNull|Value|Has)\([\w.]+,$").unwrap()
    });
    static LOOKUP: std::sync::LazyLock<regex::Regex> = std::sync::LazyLock::new(|| {
        regex::Regex::new(r"map(ValueOrNull|Value|Has)\(([\w.]+),(\{p[0-9]+:String\})\)").unwrap()
    });
    let mut params = BTreeMap::new();
    let mut missing = false;
    let query = placeholders(sql, |i, prefix| {
        match i.checked_sub(1).and_then(|i| args.get(i)) {
            Some(Value::Text(s)) => {
                let key = KEY.is_match(prefix).then(|| s.strip_prefix("$."));
                let key: Option<String> = key.flatten().and_then(|s| serde_json::from_str(s).ok());
                let time = TIME.is_match(prefix);
                let text = key
                    .as_deref()
                    .unwrap_or(if time { saturated(s) } else { s });
                let mut buf = vec![];
                escaped(&mut buf, text.as_bytes());
                params.insert(format!("param_p{i}"), String::from_utf8(buf).unwrap());
                if time {
                    format!("parseDateTime64BestEffort({{p{i}:String}},9,'UTC')")
                } else if prefix.ends_with("LIMIT ") || prefix.ends_with("OFFSET ") {
                    format!("{{p{i}:UInt64}}")
                } else {
                    format!("{{p{i}:String}}")
                }
            }
            Some(Value::Real(n)) => n.to_string(),
            Some(Value::Integer(n)) => n.to_string(),
            Some(Value::Null) => "NULL".into(),
            _ => {
                missing = true;
                String::new()
            }
        }
    });
    if missing {
        return Err(failure("missing SQL argument"));
    }
    let query = LOOKUP.replace_all(&query, |found: &regex::Captures| {
        let (map, key) = (&found[2], &found[3]);
        match &found[1] {
            "Value" => format!("{map}[{key}]"),
            "Has" => format!("mapContains({map},{key})"),
            _ => format!("if(mapContains({map},{key}),{map}[{key}],NULL)"),
        }
    });
    Ok((query.into_owned(), params.into_iter().collect()))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn exceptions_read_like_clickhouse_go() {
        assert_eq!(
            go_exception(
                "Code: 60. DB::Exception: Unknown table expression identifier 'x' in scope SELECT (a). (UNKNOWN_TABLE) (version 24.8.1.1 (official build))\n"
            ),
            "code: 60, message: Unknown table expression identifier 'x' in scope SELECT (a)"
        );
        assert_eq!(go_exception("not an exception"), "not an exception");
        // What 24.8 answers when a read fails after it wrote the names.
        let answer = "[\"a\", \"b\"]\n[\"Code: 159. DB::Exception: Timeout exceeded: elapsed 1.003 seconds, maximum: 1. (TIMEOUT_EXCEEDED) (version 24.8.14.39 (official build))\"]\n";
        assert!(
            go_exception(&exception_text(answer))
                .starts_with("code: 159, message: Timeout exceeded")
        );
        assert_eq!(
            exception_text("Code: 62. DB::Exception: Syntax error"),
            "Code: 62. DB::Exception: Syntax error"
        );
    }

    #[test]
    fn time_bounds_saturate() {
        for (at, kept) in [
            ("0001-01-01T00:00:00.000000000Z", "1970-01-01T00:00:00Z"),
            ("9999-12-31T00:00:00.000000000Z", "2106-02-07T06:28:15Z"),
            (
                "2026-01-02T03:04:05.000000006Z",
                "2026-01-02T03:04:05.000000006Z",
            ),
        ] {
            let (_, args) = bind(
                "SELECT 1 FROM logs WHERE timestamp>=?1 AND body=?2",
                &[Value::Text(at.into()), Value::Text(at.into())],
            )
            .unwrap();
            assert_eq!(args[0].1, kept);
            assert_eq!(args[1].1, at);
        }
    }

    #[test]
    fn typed_parameters() {
        let s = "ü?\t\n\\";
        let (sql, args) = bind("SELECT '?',?2,?3,?4,?1,?1 FROM logs WHERE timestamp BETWEEN ?5 AND ?6 LIMIT ?7 OFFSET ?8",
            &[Value::Text(s.into()), Value::Null, Value::Integer(-9), Value::Real(0.25),
              Value::Text("2026-01-01".into()),Value::Text("2026-01-02".into()),Value::Text("3".into()),Value::Text("1".into())]).unwrap();
        assert_eq!(
            sql,
            "SELECT '?',NULL,-9,0.25,{p1:String},{p1:String} FROM logs WHERE timestamp BETWEEN parseDateTime64BestEffort({p5:String},9,'UTC') AND parseDateTime64BestEffort({p6:String},9,'UTC') LIMIT {p7:UInt64} OFFSET {p8:UInt64}"
        );
        assert_eq!(args.len(), 5);
        assert_eq!(args[0].1, "ü?\\t\\n\\\\");
        assert!(bind("SELECT ?2", &[Value::Null]).is_err());
        let path = Value::Text(r#"$."a\"b""#.into());
        let (sql, args) = bind(
            "SELECT mapValueOrNull(tags,?1) FROM m WHERE mapValue(tags,?1)=?2 AND NOT mapHas(x.tags,?1)",
            &[path, Value::Text("$.v".into())],
        )
        .unwrap();
        assert_eq!(
            sql,
            "SELECT if(mapContains(tags,{p1:String}),tags[{p1:String}],NULL) FROM m WHERE tags[{p1:String}]={p2:String} AND NOT mapContains(x.tags,{p1:String})"
        );
        let args: Vec<_> = args.iter().map(|(_, v)| v.as_str()).collect();
        assert_eq!(args, ["a\"b", "$.v"]);
    }

    #[test]
    fn a_read_inside_a_read_waits_for_nobody() {
        let slots: &'static Slots = Box::leak(Box::new(Slots::new(1)));
        let outer = slots.acquire(Duration::ZERO).unwrap();
        let inner = slots.acquire(Duration::ZERO).unwrap();
        drop(outer);
        let elsewhere = || {
            std::thread::spawn(|| slots.acquire(Duration::ZERO).is_some())
                .join()
                .unwrap()
        };
        assert!(!elsewhere());
        drop(inner);
        assert!(elsewhere());
    }

    #[test]
    fn transient_failures_are_retryable() {
        let classify = |status: &str, code: Option<&str>, body: &str| {
            let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
            let port = listener.local_addr().unwrap().port();
            let response = format!(
                "HTTP/1.1 {status}\r\n{}Content-Length: {}\r\nConnection: close\r\n\r\n{body}",
                code.map(|c| format!("X-ClickHouse-Exception-Code: {c}\r\n"))
                    .unwrap_or_default(),
                body.len()
            );
            let server = std::thread::spawn(move || {
                use std::io::Read;
                let (mut stream, _) = listener.accept().unwrap();
                let mut buf = [0; 4096];
                let _ = stream.read(&mut buf);
                stream.write_all(response.as_bytes()).unwrap();
            });
            let error = store(&format!("http://127.0.0.1:{port}"))
                .command("SELECT 1")
                .unwrap_err();
            server.join().unwrap();
            crate::Error::from(error).is_transient()
        };
        assert!(classify(
            "500 Internal Server Error",
            Some("252"),
            "Code: 252. DB::Exception: Too many parts (300)."
        ));
        assert!(classify(
            "503 Service Unavailable",
            None,
            "Code: 202. DB::Exception: Too many simultaneous queries."
        ));
        assert!(classify(
            "500 Internal Server Error",
            Some("241"),
            "Code: 241. DB::Exception: Memory limit exceeded"
        ));
        assert!(!classify(
            "500 Internal Server Error",
            Some("252"),
            "Code: 252. DB::Exception: Too many partitions for single INSERT block (more than 100)."
        ));
        assert!(!classify(
            "400 Bad Request",
            Some("62"),
            "Code: 62. DB::Exception: Syntax error"
        ));
        assert!(!classify(
            "404 Not Found",
            Some("60"),
            "Code: 60. DB::Exception: Table traceway.x does not exist."
        ));
        for status in [
            "429 Too Many Requests",
            "502 Bad Gateway",
            "503 Service Unavailable",
            "504 Gateway Timeout",
        ] {
            assert!(classify(status, None, "upstream unavailable"));
        }
        assert!(!classify(
            "503 Service Unavailable",
            Some("62"),
            "Code: 62. DB::Exception: Syntax error"
        ));
        assert!(!classify("500 Internal Server Error", None, "unknown"));
        let closed = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let url = format!("http://{}", closed.local_addr().unwrap());
        drop(closed);
        let refused = store(&url).command("SELECT 1").unwrap_err();
        assert!(crate::Error::from(refused).is_transient());
        assert_eq!(
            exception_code(None, "Code: 209. DB::NetException: Timeout"),
            Some(209)
        );
        assert_eq!(exception_code(None, "oops"), None);
    }

    fn store(url: &str) -> Store {
        Store {
            client: Client::new(),
            url: url.into(),
            user: String::new(),
            password: String::new(),
            database: String::new(),
            batches: RefCell::default(),
            partitions: RefCell::default(),
            until: std::cell::Cell::default(),
        }
    }

    #[test]
    fn http_address_from_go_variables() {
        assert_eq!(http_url("http://ch:1", "x:9000", "false"), "http://ch:1");
        assert_eq!(
            http_url("", "ch.local:9000", "false"),
            "http://ch.local:8123"
        );
        assert_eq!(http_url("", "ch.cloud:9440", ""), "https://ch.cloud:8443");
        assert_eq!(http_url("", "", "false"), "http://localhost:8123");
        assert_eq!(http_url("", "[::1]:9000", "false"), "http://[::1]:8123");
        assert_eq!(http_url("", "ch", "true"), "https://ch:8443");
    }

    #[test]
    fn partitions_per_insert() {
        let key = |table: &str, at: &str| {
            partition_key(&partition_value(
                table,
                &["project_id", "recorded_at"],
                &[Value::Text("p".into()), Value::Text(at.into())],
            ))
        };
        assert_eq!(
            key("INSERT INTO spans_v2", "2026-03-04T23:59:59.999999999Z"),
            Some(20260304)
        );
        assert_eq!(
            key("INSERT INTO metric_exemplars", "2026-03-04T01:00:00Z"),
            Some(20260300)
        );
        assert_eq!(
            key("INSERT INTO check_results", "2026-03-04T01:00:00Z"),
            None
        );
        assert_eq!(
            key("INSERT INTO metric_points", "2026-03-04 01:00:00"),
            Some(20260304)
        );

        let store = Store {
            client: Client::new(),
            url: "http://127.0.0.1:9".into(),
            user: String::new(),
            password: String::new(),
            database: String::new(),
            batches: RefCell::default(),
            partitions: RefCell::default(),
            until: std::cell::Cell::default(),
        };
        store.begin();
        let day = |i: i64| {
            Value::Text(crate::stamp(
                chrono::DateTime::from_timestamp(1_700_000_000 + i * 86_400, 0).unwrap(),
            ))
        };
        let insert =
            "INSERT INTO metric_points(project_id,name,value,tags,recorded_at) VALUES(?,?,?,?,?)";
        let row = |i| {
            vec![
                Value::Text("p".into()),
                Value::Text("m".into()),
                Value::Real(1.),
                Value::Text("{}".into()),
                day(i),
            ]
        };
        for i in 0..MAX_PARTITIONS_PER_INSERT as i64 {
            store.execute(insert, row(i)).unwrap();
            store.execute(insert, row(i)).unwrap();
        }
        assert!(store.execute(insert, row(-1)).is_err());
        store.execute(insert, row(5)).unwrap();
        store.discard();
        store.begin();
        store.execute(insert, row(-1)).unwrap();
        store.discard();
    }
}
