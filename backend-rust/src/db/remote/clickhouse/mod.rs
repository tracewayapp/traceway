//! The telemetry, in ClickHouse, reached over its HTTP interface.

mod bind;
mod exception;
mod insert;
mod native;
mod query;
mod row;
mod slots;

use std::{
    cell::{Cell, RefCell},
    collections::HashMap,
    io::{Read, Write},
    sync::{Arc, Mutex, OnceLock},
    thread,
    time::{Duration, Instant},
};

use lz4_flex::frame::{FrameDecoder, FrameEncoder};
use reqwest::{
    blocking::{Client, RequestBuilder, Response},
    header::{ACCEPT_ENCODING, CONTENT_ENCODING, HeaderMap},
    redirect::Policy,
};
use rusqlite::{Result, types::Value};

use super::{failure, setting};
use crate::monitoring::sql;
use exception::{exception, unavailable};
use insert::{Lines, Pending};
use native::Types;
pub use query::Stream;
use slots::{Slot, Slots};

/// Longest answer read of a statement that has none to give, or failed.
const MAX_MESSAGE: u64 = 1 << 20;
/// An insert of a few rows is not worth compressing.
const COMPRESSED_FROM: usize = 4 << 10;
const CONNECT_TIMEOUT: Duration = Duration::from_secs(10);
/// Shorter than ClickHouse keeps an idle connection (10 seconds in older versions), so an insert is
/// never written to one the server has just closed.
const IDLE_TIMEOUT: Duration = Duration::from_secs(5);
/// How long a statement may take that nobody set a limit for.
const ANSWER_TIMEOUT: Duration = Duration::from_secs(300);
/// The seconds a read may take on the server.
const READ_LIMIT: u64 = 60;

const SETTINGS: &[(&str, &str)] = &[
    ("date_time_input_format", "best_effort"),
    ("output_format_json_quote_64bit_integers", "0"),
    ("output_format_json_validate_utf8", "1"),
    ("session_timezone", "UTC"),
    // The status then tells whether the statement succeeded, for all of its result.
    ("wait_end_of_query", "1"),
    ("enable_http_compression", "1"),
];

/// Lets inserts of several requests share a part. Every waiting insert holds a connection, so the wait is
/// kept short. The limit on partitions is checked for a whole flush, which mixes requests: it is
/// switched off here, and `Pending` holds each insert to it.
const ASYNC_INSERT: &[(&str, &str)] = &[
    ("async_insert", "1"),
    ("wait_for_async_insert", "1"),
    ("throw_on_max_partitions_per_insert_block", "0"),
    ("async_insert_busy_timeout_ms", "200"),
];

#[derive(Clone)]
struct Server {
    client: Client,
    url: String,
    user: String,
    password: String,
    /// Empty for the default database of the user.
    database: String,
    /// The tables written to so far.
    tables: Arc<Mutex<HashMap<String, Arc<Types>>>>,
    /// Where inserts wait for others, by their statement.
    lines: Arc<Lines>,
    /// What each insert is sent with, once the server was asked what it knows.
    insert_settings: Arc<OnceLock<Vec<(String, String)>>>,
}

/// Rows to insert, in the `Native` format, which takes one block behind another.
#[derive(Default)]
struct Rows<'a> {
    count: usize,
    blocks: Vec<&'a [u8]>,
}

/// When a statement is sent again.
#[derive(Clone, Copy, PartialEq)]
enum Retry {
    Never,
    /// Nobody was listening, so it has not run.
    Refused,
}

/// A client of the server, with the rows it holds back until they are committed.
pub struct Store {
    server: Server,
    pending: RefCell<Pending>,
    /// When its reads must be done, if whoever asked said so.
    until: Cell<Option<Instant>>,
}

impl Store {
    pub fn connect() -> anyhow::Result<Self> {
        let explicit = setting("CLICKHOUSE_HTTP_URL", "");
        let url = if explicit.is_empty() {
            let url = http_url(
                &setting("CLICKHOUSE_SERVER", ""),
                &setting("CLICKHOUSE_TLS", ""),
            );
            eprintln!(
                "ClickHouse: using the HTTP interface at {url}, derived from CLICKHOUSE_SERVER and CLICKHOUSE_TLS; set CLICKHOUSE_HTTP_URL to override"
            );
            url
        } else {
            explicit
        };
        Ok(Self::new(Server {
            client: Client::builder()
                .no_proxy()
                .redirect(Policy::none())
                .connect_timeout(CONNECT_TIMEOUT)
                .pool_idle_timeout(IDLE_TIMEOUT)
                .build()?,
            url,
            user: setting("CLICKHOUSE_USERNAME", "default"),
            password: setting("CLICKHOUSE_PASSWORD", ""),
            database: setting("CLICKHOUSE_DATABASE", ""),
            tables: Arc::default(),
            lines: Arc::default(),
            insert_settings: Arc::default(),
        }))
    }

    fn new(server: Server) -> Self {
        Self {
            server,
            pending: RefCell::default(),
            until: Cell::default(),
        }
    }

    /// Another client of the same server, with nothing held back and no limit.
    pub fn writer(&self) -> Self {
        Self::new(self.server.clone())
    }

    pub fn limit(&self, until: Instant) {
        self.until.set(Some(until));
    }

    /// Runs a statement without a result.
    pub fn command(&self, sql: &str) -> Result<()> {
        self.request(sql, Rows::default(), &[])
            .and_then(Answer::finish)
    }

    /// Runs a statement without a result, with arguments.
    pub fn command_with(&self, sql: &str, args: &[Value]) -> Result<()> {
        let (sql, params) = bind::bind(sql, args)?;
        self.request(&sql, Rows::default(), &params)
            .and_then(Answer::finish)
    }

    /// Runs a statement, with the rows it inserts, and reports it.
    fn request(&self, sql: &str, rows: Rows, params: &[(String, String)]) -> Result<Answer> {
        let database = sql::Database {
            system: "clickhouse",
            name: self.server.database.clone().into(),
        };
        let retry = match rows.count {
            0 => Retry::Never,
            _ => Retry::Refused,
        };
        sql::traced(&database, sql, rows.count, || {
            self.exchange(sql, rows, params, retry)
        })
    }

    /// Sends a statement once there is a connection to spare.
    fn exchange(
        &self,
        sql: &str,
        rows: Rows,
        params: &[(String, String)],
        retry: Retry,
    ) -> Result<Answer> {
        let sent = || {
            let slot = Slots::shared()
                .acquire(self.at_most(Slots::PATIENCE))
                .ok_or_else(|| unavailable("every connection stayed in use"))?;
            let timeout = self.at_most(ANSWER_TIMEOUT);
            let response = self
                .server
                .send(sql, &rows.blocks, params, retry, timeout)?;
            Ok(Answer {
                response,
                _slot: slot,
            })
        };
        sent().map_err(|e| self.out_of_time().unwrap_or(e))
    }

    /// `duration`, or what is left of the time for this client's reads.
    fn at_most(&self, duration: Duration) -> Duration {
        self.until.get().map_or(duration, |until| {
            duration.min(until.saturating_duration_since(Instant::now()))
        })
    }

    fn out_of_time(&self) -> Option<rusqlite::Error> {
        self.at_most(Duration::MAX)
            .is_zero()
            .then(|| failure("the time for this request is up"))
    }

    /// The seconds the server may spend on the next read.
    fn read_limit(&self) -> Result<u64> {
        if let Some(error) = self.out_of_time() {
            return Err(error);
        }
        let left = self.at_most(Duration::from_secs(READ_LIMIT)).as_millis() as u64;
        Ok(left.div_ceil(1000).max(1))
    }
}

impl Server {
    fn send(
        &self,
        sql: &str,
        rows: &[&[u8]],
        params: &[(String, String)],
        retry: Retry,
        timeout: Duration,
    ) -> Result<Response> {
        let mut request = self
            .client
            .post(&self.url)
            .timeout(timeout)
            .query(params)
            .basic_auth(&self.user, Some(&self.password))
            .header(ACCEPT_ENCODING, "lz4")
            .query(SETTINGS);
        if !self.database.is_empty() {
            request = request.query(&[("database", &self.database)]);
        }
        let request = if rows.is_empty() {
            request.body(sql.to_owned())
        } else {
            with_rows(request.query(&[("query", sql)]), rows)?
        };
        let response = send(request, retry).map_err(unavailable)?;
        let status = response.status();
        let code = exception_header(response.headers());
        if status.is_success() && code.is_none() {
            return Ok(response);
        }
        let message = message(response)?;
        Err(exception(code.as_deref(), status.as_u16(), &message))
    }
}

fn exception_header(headers: &HeaderMap) -> Option<String> {
    let code = headers.get("x-clickhouse-exception-code")?;
    code.to_str().ok().map(String::from)
}

fn with_rows(mut request: RequestBuilder, blocks: &[&[u8]]) -> Result<RequestBuilder> {
    if slots::async_insert() {
        request = request.query(ASYNC_INSERT);
    }
    let size: usize = blocks.iter().map(|block| block.len()).sum();
    if size <= COMPRESSED_FROM {
        return Ok(request.body(blocks.concat()));
    }
    let mut packed = FrameEncoder::new(Vec::with_capacity(size / 4));
    for block in blocks {
        packed.write_all(block).map_err(failure)?;
    }
    let packed = packed.finish().map_err(failure)?;
    Ok(request.header(CONTENT_ENCODING, "lz4").body(packed))
}

/// An insert that found nobody listening is tried again: a restart or a failover is over in a moment.
/// Once connected, the rows may have arrived and are not sent twice.
fn send(request: RequestBuilder, retry: Retry) -> reqwest::Result<Response> {
    let pauses: &[u64] = match retry {
        Retry::Never => &[],
        Retry::Refused => &[50, 100],
    };
    for pause in pauses {
        let Some(attempt) = request.try_clone() else {
            break;
        };
        match attempt.send() {
            Err(e) if e.is_connect() && !e.is_timeout() => {
                thread::sleep(Duration::from_millis(*pause));
            }
            answer => return answer,
        }
    }
    request.send()
}

/// A successful answer, which holds its connection until it is read.
struct Answer {
    response: Response,
    _slot: Slot,
}

impl Answer {
    /// Ends a statement without a result, whose answer is empty. An exception the server met after it had
    /// sent its status is in the body.
    fn finish(self) -> Result<()> {
        self.text().map(drop)
    }

    /// All of a short answer.
    fn text(self) -> Result<String> {
        let message = message(self.response)?;
        if message.contains("DB::Exception") {
            return Err(exception(None, 200, &message));
        }
        Ok(message)
    }
}

fn message(response: Response) -> Result<String> {
    let mut raw = Vec::new();
    decoded(response)
        .take(MAX_MESSAGE)
        .read_to_end(&mut raw)
        .map_err(unavailable)?;
    Ok(String::from_utf8_lossy(&raw).into_owned())
}

fn decoded(response: Response) -> Box<dyn Read + Send> {
    let encoding = response.headers().get(CONTENT_ENCODING);
    if encoding.is_some_and(|encoding| encoding == "lz4") {
        Box::new(FrameDecoder::new(response))
    } else {
        Box::new(response)
    }
}

/// The HTTP interface of a server whose address is given for the native protocol. TLS is on unless it is
/// switched off, as the environment reference has it.
fn http_url(server: &str, tls: &str) -> String {
    let host = match server.rsplit_once(':') {
        _ if server.is_empty() => "localhost",
        Some((host, port)) if port.bytes().all(|b| b.is_ascii_digit()) => host,
        _ => server,
    };
    if tls == "false" {
        format!("http://{host}:8123")
    } else {
        format!("https://{host}:8443")
    }
}

#[cfg(test)]
mod tests {
    use std::net::TcpListener;

    use super::*;

    impl Store {
        /// A client of a server at `url`, which nobody asked yet.
        pub fn at(url: &str) -> Self {
            Self::new(Server {
                client: Client::new(),
                url: url.into(),
                user: String::new(),
                password: String::new(),
                database: String::new(),
                tables: Arc::default(),
                lines: Arc::default(),
                insert_settings: Arc::default(),
            })
        }
    }

    #[test]
    fn the_http_address_follows_the_native_one() {
        for (server, tls, url) in [
            ("ch.local:9000", "false", "http://ch.local:8123"),
            ("ch.cloud:9440", "", "https://ch.cloud:8443"),
            ("", "false", "http://localhost:8123"),
            ("[::1]:9000", "false", "http://[::1]:8123"),
            ("ch", "true", "https://ch:8443"),
        ] {
            assert_eq!(http_url(server, tls), url);
        }
    }

    /// Whether the failure of a server that answers like this is worth a retry.
    fn retryable(status: &str, code: Option<&str>, body: &str) -> bool {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let url = format!("http://{}", listener.local_addr().unwrap());
        let code = code.map(|code| format!("X-ClickHouse-Exception-Code: {code}\r\n"));
        let answer = format!(
            "HTTP/1.1 {status}\r\n{}Content-Length: {}\r\nConnection: close\r\n\r\n{body}",
            code.unwrap_or_default(),
            body.len()
        );
        let server = thread::spawn(move || {
            let (mut stream, _) = listener.accept().unwrap();
            let _ = stream.read(&mut [0; 4096]);
            stream.write_all(answer.as_bytes()).unwrap();
        });
        let error = Store::at(&url).command("SELECT 1").unwrap_err();
        server.join().unwrap();
        crate::Error::from(error).is_transient()
    }

    #[test]
    fn transient_failures_are_retryable() {
        const FAILED: &str = "500 Internal Server Error";
        const BUSY: &str = "503 Service Unavailable";
        for (status, code, body) in [
            (
                FAILED,
                Some("252"),
                "Code: 252. DB::Exception: Too many parts (300).",
            ),
            (
                BUSY,
                None,
                "Code: 202. DB::Exception: Too many simultaneous queries.",
            ),
            (
                FAILED,
                Some("241"),
                "Code: 241. DB::Exception: Memory limit exceeded",
            ),
            ("429 Too Many Requests", None, "upstream unavailable"),
            ("502 Bad Gateway", None, "upstream unavailable"),
            (BUSY, None, "upstream unavailable"),
            ("504 Gateway Timeout", None, "upstream unavailable"),
        ] {
            assert!(retryable(status, code, body), "{status} {body}");
        }
        for (status, code, body) in [
            (
                FAILED,
                Some("252"),
                "Code: 252. DB::Exception: Too many partitions for single INSERT block (more than 100).",
            ),
            (
                "400 Bad Request",
                Some("62"),
                "Code: 62. DB::Exception: Syntax error",
            ),
            (
                "404 Not Found",
                Some("60"),
                "Code: 60. DB::Exception: Table traceway.x does not exist.",
            ),
            (BUSY, Some("62"), "Code: 62. DB::Exception: Syntax error"),
            (FAILED, None, "unknown"),
        ] {
            assert!(!retryable(status, code, body), "{status} {body}");
        }
    }

    #[test]
    fn a_server_that_is_down_is_worth_a_retry() {
        let closed = TcpListener::bind("127.0.0.1:0").unwrap();
        let url = format!("http://{}", closed.local_addr().unwrap());
        drop(closed);
        let refused = Store::at(&url).command("SELECT 1").unwrap_err();
        assert!(crate::Error::from(refused).is_transient());
    }

    #[test]
    fn a_read_ends_with_its_request() {
        let store = Store::at("http://127.0.0.1:9");
        assert_eq!(store.read_limit().unwrap(), READ_LIMIT);
        store.limit(Instant::now() + Duration::from_millis(2500));
        assert_eq!(store.read_limit().unwrap(), 3);
        store.limit(Instant::now());
        assert!(store.read_limit().is_err());
    }
}
