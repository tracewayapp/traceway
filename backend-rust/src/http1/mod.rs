//! Go's net/http HTTP/1.x server, as far as a client can tell, in front of the axum router:
//! the same parsing and rejections, framing, keep-alive rules and gzhttp compression.

mod out;
mod sniff;
pub mod url;

use crate::unwind::Lock;
use axum::{
    body::{Body, Bytes},
    extract::ConnectInfo,
    http::{self, HeaderMap, HeaderName, HeaderValue},
    response::Response,
};
use std::os::fd::AsRawFd;
use std::{
    future::poll_fn,
    io,
    net::SocketAddr,
    pin::Pin,
    sync::{Arc, Mutex},
    task::{Context, Poll, ready},
    time::Duration,
};
use tokio::{
    io::{AsyncRead, AsyncWrite, ReadBuf},
    net::{
        TcpListener,
        tcp::{OwnedReadHalf, OwnedWriteHalf},
    },
    sync::watch,
    time::{Instant, Sleep},
};
use tower::ServiceExt;

const MAX_HEADER_BYTES: u64 = (1 << 20) + 4096;
const MAX_HEADER_VALUES: usize = 500;
const POST_HANDLER_READ: u64 = 256 << 10;
const READ_HEADER_TIMEOUT: Duration = Duration::from_secs(15);
const READ_TIMEOUT: Duration = Duration::from_secs(3600);
const IDLE_TIMEOUT: Duration = Duration::from_secs(120);

/// The request target as Go parsed it, for handlers that need more than the normalized `Uri`.
#[derive(Clone, Debug)]
pub struct Target {
    pub url: url::Url,
    /// `scheme://host` of an absolute-form target, as URL.String writes it.
    pub origin: String,
    pub force_query: bool,
}

tokio::task_local! {
    static CURRENT: Arc<Conn>;
}

/// http.ResponseController.SetReadDeadline on the connection serving the current request.
pub fn set_read_deadline(at: Option<Instant>) {
    let _ = CURRENT.try_with(|c| c.rd.guard().set_deadline(at));
}

/// Go's decoded URL.Path of a request.
pub fn path(parts: &http::request::Parts) -> String {
    match parts.extensions.get::<Target>() {
        Some(t) => String::from_utf8_lossy(&t.url.path).into_owned(),
        None => String::from_utf8_lossy(
            &url::unescape(parts.uri.path().as_bytes(), url::PATH)
                .unwrap_or_else(|| parts.uri.path().into()),
        )
        .into_owned(),
    }
}

/// Go's URL.RawQuery of a request, whole: the `Uri` is cut at 65534 bytes.
pub fn raw_query(parts: &http::request::Parts) -> std::borrow::Cow<'_, str> {
    match parts.extensions.get::<Target>() {
        Some(t) => String::from_utf8_lossy(&t.url.raw_query),
        None => parts.uri.query().unwrap_or("").into(),
    }
}

pub async fn serve<S>(listener: TcpListener, service: S, mut stop: watch::Receiver<bool>)
where
    S: tower::Service<http::Request<Body>, Response = Response, Error = std::convert::Infallible>
        + Clone
        + Send
        + 'static,
    S::Future: Send,
{
    let mut tasks = tokio::task::JoinSet::new();
    let mut delay = Duration::ZERO;
    loop {
        tokio::select! {
            accepted = listener.accept() => match accepted {
                Ok((stream, peer)) => {
                    delay = Duration::ZERO;
                    let _ = stream.set_nodelay(true);
                    let (rd, wr) = stream.into_split();
                    tasks.spawn(serve_conn(rd, wr, peer, service.clone(), stop.clone()));
                }
                Err(_) => {
                    delay = (delay * 2).clamp(Duration::from_millis(5), Duration::from_secs(1));
                    tokio::time::sleep(delay).await;
                }
            },
            _ = stop.changed() => break,
            Some(_) = tasks.join_next(), if !tasks.is_empty() => {}
        }
    }
    drop(listener);
    while tasks.join_next().await.is_some() {}
}

#[derive(Default)]
enum Continue {
    #[default]
    None,
    Wanted,
    Writing(usize),
    Done,
}

#[derive(Default)]
enum Framing {
    #[default]
    Empty,
    Length(u64),
    Chunked {
        n: u64,
        check_end: bool,
        excess: i64,
    },
}

#[derive(Default)]
struct BodyState {
    generation: u64,
    framing: Framing,
    saw_eof: bool,
    closed: bool,
    early_close: bool,
    closing: bool,
    cont: Continue,
    error: Option<String>,
}

impl BodyState {
    fn remains(&self) -> bool {
        !matches!(self.framing, Framing::Empty) && !self.saw_eof
    }
}

struct Rd {
    io: OwnedReadHalf,
    deadline: Option<Pin<Box<Sleep>>>,
    buf: Vec<u8>,
    pos: usize,
    remain: u64,
    eof: bool,
    failed: bool,
    body: BodyState,
}

struct Conn {
    rd: Mutex<Rd>,
    wr: Mutex<OwnedWriteHalf>,
    failure: Mutex<Option<String>>,
}

/// The connection a request came in on, for work that runs on another thread.
#[derive(Clone)]
pub struct Client(Arc<Conn>);
impl Client {
    #[allow(dead_code)]
    pub fn set_read_deadline(&self, at: Option<Instant>) {
        self.0.rd.guard().set_deadline(at)
    }
    /// What went wrong inside while the request was answered, for the server's log.
    pub fn failed(&self, message: Option<String>) -> Option<String> {
        std::mem::replace(&mut *self.0.failure.guard(), message)
    }
    /// Whether the other side hung up, which nothing reads while a request is being answered. Like
    /// Go's background read, which cancels the request then.
    pub fn gone(&self) -> bool {
        let rd = self.0.rd.guard();
        let mut byte = 0u8;
        // SAFETY: the socket is open as long as `rd` is, and one byte of a live variable is written.
        let n = unsafe {
            libc::recv(
                rd.io.as_ref().as_raw_fd(),
                (&raw mut byte).cast(),
                1,
                libc::MSG_PEEK | libc::MSG_DONTWAIT,
            )
        };
        n == 0
            || (n < 0
                && !matches!(
                    std::io::Error::last_os_error().kind(),
                    std::io::ErrorKind::WouldBlock | std::io::ErrorKind::Interrupted
                ))
    }
}
thread_local! {
    static SERVING: std::cell::RefCell<Option<Client>> = const { std::cell::RefCell::new(None) };
}
/// The client this thread or task is answering.
pub fn client() -> Option<Client> {
    CURRENT
        .try_with(|conn| Client(conn.clone()))
        .ok()
        .or_else(|| SERVING.with_borrow(Clone::clone))
}
/// Runs `f` for a client, on a thread that is not its connection's.
pub fn serving<T>(client: Option<Client>, f: impl FnOnce() -> T) -> T {
    struct Restore(Option<Client>);
    impl Drop for Restore {
        fn drop(&mut self) {
            SERVING.replace(self.0.take());
        }
    }
    let _restore = Restore(SERVING.replace(client));
    f()
}

enum ReadErr {
    Eof,
    Timeout,
    Io,
}

impl Rd {
    fn set_deadline(&mut self, at: Option<Instant>) {
        self.deadline = at.map(|at| Box::pin(tokio::time::sleep_until(at)));
    }
    fn buffered(&self) -> &[u8] {
        &self.buf[self.pos..]
    }
    fn consume(&mut self, n: usize) {
        self.pos += n;
        if self.pos == self.buf.len() {
            self.buf.clear();
            self.pos = 0;
        }
    }
    fn take(&mut self, n: usize) -> Vec<u8> {
        let out = self.buffered()[..n].to_vec();
        self.consume(n);
        out
    }
    /// Reads up to `max` more bytes; Ok(0) at end of stream or the head limit.
    fn poll_fill(&mut self, cx: &mut Context<'_>, max: usize) -> Poll<Result<usize, ReadErr>> {
        if self.failed {
            return Poll::Ready(Err(ReadErr::Io));
        }
        if self.eof || self.remain == 0 {
            return Poll::Ready(Ok(0));
        }
        if let Some(sleep) = self.deadline.as_mut()
            && sleep.as_mut().poll(cx).is_ready()
        {
            return Poll::Ready(Err(ReadErr::Timeout));
        }
        if self.pos > 0 {
            self.buf.drain(..self.pos);
            self.pos = 0;
        }
        let want = max
            .min(usize::try_from(self.remain).unwrap_or(usize::MAX))
            .max(1);
        let len = self.buf.len();
        self.buf.resize(len + want, 0);
        let mut rb = ReadBuf::new(&mut self.buf[len..]);
        let result = Pin::new(&mut self.io).poll_read(cx, &mut rb);
        let n = rb.filled().len();
        self.buf.truncate(len + n);
        match result {
            Poll::Pending => Poll::Pending,
            Poll::Ready(Err(_)) => {
                self.failed = true;
                Poll::Ready(Err(ReadErr::Io))
            }
            Poll::Ready(Ok(())) => {
                if n == 0 {
                    self.eof = true;
                } else if self.remain != u64::MAX {
                    self.remain -= n as u64;
                }
                Poll::Ready(Ok(n))
            }
        }
    }
}

impl Conn {
    async fn fill(&self, max: usize, deadline: Instant) -> Result<usize, ReadErr> {
        tokio::time::timeout_at(deadline, poll_fn(|cx| self.rd.guard().poll_fill(cx, max)))
            .await
            .unwrap_or(Err(ReadErr::Timeout))
    }
    async fn write(&self, mut data: &[u8]) -> io::Result<()> {
        while !data.is_empty() {
            let n = poll_fn(|cx| Pin::new(&mut *self.wr.guard()).poll_write(cx, data)).await?;
            if n == 0 {
                return Err(io::ErrorKind::WriteZero.into());
            }
            data = &data[n..];
        }
        Ok(())
    }
    async fn shutdown_write(&self) {
        let _ = poll_fn(|cx| Pin::new(&mut *self.wr.guard()).poll_shutdown(cx)).await;
    }
}

/// Go's bufio.Reader.ReadLine through textproto: a line without its line end, or what
/// arrived before the stream ended; an error only when nothing did.
async fn read_line(conn: &Conn, deadline: Instant) -> Result<Vec<u8>, ReadErr> {
    let mut line = vec![];
    loop {
        {
            let mut rd = conn.rd.guard();
            let data = rd.buffered();
            if let Some(i) = data.iter().position(|&b| b == b'\n') {
                let mut l = rd.take(i + 1);
                l.pop();
                line.extend(l);
                if line.last() == Some(&b'\r') {
                    line.pop();
                }
                return Ok(line);
            }
            if data.len() >= 4096 {
                let n = data.len();
                line.extend(rd.take(n));
            }
        }
        match conn.fill(4096, deadline).await {
            Ok(0) | Err(_) if !conn.rd.guard().buffered().is_empty() => {
                let mut rd = conn.rd.guard();
                let n = rd.buffered().len();
                line.extend(rd.take(n));
                return Ok(line);
            }
            Ok(0) if line.is_empty() => return Err(ReadErr::Eof),
            Err(e) if line.is_empty() => return Err(e),
            Ok(0) | Err(_) => return Ok(line),
            Ok(_) => {}
        }
    }
}

async fn peek_byte(conn: &Conn, deadline: Instant) -> Option<u8> {
    loop {
        if let Some(&b) = conn.rd.guard().buffered().first() {
            return Some(b);
        }
        match conn.fill(4096, deadline).await {
            Ok(0) | Err(_) => return None,
            Ok(_) => {}
        }
    }
}

enum Fail {
    Silent,
    TooLarge,
    UnsupportedTe,
    Status(u16, &'static str),
    Bad,
}

struct Head {
    method: String,
    request_uri: Vec<u8>,
    major: u8,
    minor: u8,
    url: url::Url,
    force_query: bool,
    absolute: Option<String>,
    headers: Vec<(String, Vec<u8>)>,
    host: Vec<u8>,
    close: bool,
    framing: Framing,
    h2_upgrade: bool,
}

impl Head {
    fn at_least_11(&self) -> bool {
        self.major > 1 || self.major == 1 && self.minor >= 1
    }
    fn get(&self, key: &str) -> Option<&[u8]> {
        self.headers
            .iter()
            .find(|(k, _)| k == key)
            .map(|(_, v)| &v[..])
    }
    fn values(&self, key: &str) -> Vec<&[u8]> {
        self.headers
            .iter()
            .filter(|(k, _)| k == key)
            .map(|(_, v)| &v[..])
            .collect()
    }
    fn remove(&mut self, key: &str) {
        self.headers.retain(|(k, _)| k != key)
    }
}

fn is_token_byte(c: u8) -> bool {
    c.is_ascii_alphanumeric()
        || matches!(
            c,
            b'!' | b'#'
                | b'$'
                | b'%'
                | b'&'
                | b'\''
                | b'*'
                | b'+'
                | b'-'
                | b'.'
                | b'^'
                | b'_'
                | b'`'
                | b'|'
                | b'~'
        )
}

fn valid_value_byte(c: u8) -> bool {
    c == b'\t' || c >= 0x20 && c != 0x7f
}

/// Go's canonicalMIMEHeaderKey; None for a key textproto refuses.
fn canonical_key(k: &[u8]) -> Option<String> {
    if k.is_empty() {
        return None;
    }
    let mut spaced = false;
    for &c in k {
        if c == b' ' {
            spaced = true;
        } else if !is_token_byte(c) {
            return None;
        }
    }
    if spaced {
        return Some(String::from_utf8_lossy(k).into_owned());
    }
    Some(canonical(k))
}

pub fn canonical(k: &[u8]) -> String {
    let mut upper = true;
    k.iter()
        .map(|&c| {
            let c = if upper {
                c.to_ascii_uppercase()
            } else {
                c.to_ascii_lowercase()
            };
            upper = c == b'-';
            c as char
        })
        .collect()
}

fn trim(s: &[u8]) -> &[u8] {
    let s = &s[s
        .iter()
        .position(|&c| c != b' ' && c != b'\t')
        .unwrap_or(s.len())..];
    &s[..s
        .iter()
        .rposition(|&c| c != b' ' && c != b'\t')
        .map_or(0, |i| i + 1)]
}

/// textproto.TrimString: ASCII space, tab, CR and LF.
fn trim_string(s: &[u8]) -> &[u8] {
    let ws = |c: &u8| matches!(c, b' ' | b'\t' | b'\n' | b'\r');
    let s = &s[s.iter().position(|c| !ws(c)).unwrap_or(s.len())..];
    &s[..s.iter().rposition(|c| !ws(c)).map_or(0, |i| i + 1)]
}

/// net/http's hasToken: a case-insensitive token bounded by space, comma or tab.
pub fn has_token(v: &[u8], token: &[u8]) -> bool {
    if token.len() > v.len() || token.is_empty() {
        return false;
    }
    let boundary = |b: u8| matches!(b, b' ' | b',' | b'\t');
    (0..=v.len() - token.len()).any(|sp| {
        (sp == 0 || boundary(v[sp - 1]))
            && (sp + token.len() == v.len() || boundary(v[sp + token.len()]))
            && v[sp..sp + token.len()].eq_ignore_ascii_case(token)
    })
}

/// httpguts.HeaderValuesContainsToken.
fn values_contain_token(values: &[&[u8]], token: &[u8]) -> bool {
    values.iter().any(|v| {
        v.split(|&c| c == b',').any(|t| {
            let t = trim(t);
            t.len() == token.len()
                && t.iter().all(|c| c.is_ascii())
                && t.eq_ignore_ascii_case(token)
        })
    })
}

async fn read_mime(
    conn: &Conn,
    deadline: Instant,
    max_values: usize,
) -> Result<Vec<(String, Vec<u8>)>, Result<ReadErr, Fail>> {
    let mut headers = vec![];
    if matches!(peek_byte(conn, deadline).await, Some(b' ' | b'\t')) {
        let line = read_line(conn, deadline).await.map_err(Ok)?;
        return Err(Err(if line.len() > 80 {
            Fail::TooLarge
        } else {
            Fail::Bad
        }));
    }
    let mut count = 0;
    loop {
        let first = read_line(conn, deadline).await.map_err(Ok)?;
        if first.is_empty() {
            return Ok(headers);
        }
        if !first.contains(&b':') {
            return Err(Err(Fail::Bad));
        }
        let mut kv = trim(&first).to_vec();
        loop {
            let mut spaces = 0;
            loop {
                let next = {
                    let mut rd = conn.rd.guard();
                    let next = rd.buffered().first().copied();
                    if let Some(b' ' | b'\t') = next {
                        rd.consume(1);
                        spaces += 1;
                    }
                    next
                };
                match next {
                    Some(b' ' | b'\t') => {}
                    Some(_) => break,
                    None if matches!(conn.fill(4096, deadline).await, Ok(n) if n > 0) => {}
                    None => break,
                }
            }
            if spaces == 0 {
                break;
            }
            kv.push(b' ');
            let line = read_line(conn, deadline).await.map_err(Ok)?;
            kv.extend_from_slice(trim(&line));
        }
        let colon = kv.iter().position(|&c| c == b':').unwrap();
        let Some(key) = canonical_key(&kv[..colon]) else {
            return Err(Err(Fail::Bad));
        };
        let value = &kv[colon + 1..];
        if !value.iter().all(|&c| valid_value_byte(c)) {
            return Err(Err(Fail::Bad));
        }
        count += 1;
        if count > max_values {
            return Err(Err(Fail::TooLarge));
        }
        let value = &value[value
            .iter()
            .position(|&c| c != b' ' && c != b'\t')
            .unwrap_or(value.len())..];
        headers.push((key, value.to_vec()));
    }
}

fn parse_version(v: &[u8]) -> Option<(u8, u8)> {
    match v {
        b"HTTP/1.1" => Some((1, 1)),
        b"HTTP/1.0" => Some((1, 0)),
        [b'H', b'T', b'T', b'P', b'/', a, b'.', b] if a.is_ascii_digit() && b.is_ascii_digit() => {
            Some((a - b'0', b - b'0'))
        }
        _ => None,
    }
}

fn valid_host(h: &[u8]) -> bool {
    h.iter().all(|&c| {
        c.is_ascii_alphanumeric()
            || matches!(
                c,
                b'!' | b'$'
                    | b'%'
                    | b'&'
                    | b'('
                    | b')'
                    | b'*'
                    | b'+'
                    | b','
                    | b'-'
                    | b'.'
                    | b':'
                    | b';'
                    | b'='
                    | b'['
                    | b'\''
                    | b']'
                    | b'_'
                    | b'~'
            )
    })
}

async fn read_request(conn: &Conn, deadline: Instant, after_post: bool) -> Result<Head, Fail> {
    conn.rd.guard().remain = MAX_HEADER_BYTES;
    let result = read_head(conn, deadline, after_post).await;
    let mut rd = conn.rd.guard();
    if result.is_err() && rd.remain == 0 {
        return Err(Fail::TooLarge);
    }
    rd.remain = u64::MAX;
    result
}

async fn read_head(conn: &Conn, deadline: Instant, after_post: bool) -> Result<Head, Fail> {
    let io = |e: ReadErr| match e {
        ReadErr::Eof => Fail::Bad,
        ReadErr::Timeout | ReadErr::Io => Fail::Silent,
    };
    if after_post {
        for _ in 0..4 {
            if conn.rd.guard().buffered().len() >= 4 {
                break;
            }
            if !matches!(conn.fill(4096, deadline).await, Ok(n) if n > 0) {
                break;
            }
        }
        let mut rd = conn.rd.guard();
        let n = rd
            .buffered()
            .iter()
            .take(4)
            .take_while(|&&b| b == b'\r' || b == b'\n')
            .count();
        rd.consume(n);
    }
    let line = read_line(conn, deadline).await.map_err(|e| match e {
        ReadErr::Eof | ReadErr::Timeout | ReadErr::Io => Fail::Silent,
    })?;
    let mut parts = line.splitn(2, |&c| c == b' ');
    let (Some(method), Some(rest)) = (parts.next(), parts.next()) else {
        return Err(Fail::Bad);
    };
    let mut parts = rest.splitn(2, |&c| c == b' ');
    let (Some(target), Some(proto)) = (parts.next(), parts.next()) else {
        return Err(Fail::Bad);
    };
    if method.is_empty() || !method.iter().all(|&c| is_token_byte(c)) {
        return Err(Fail::Bad);
    }
    let (major, minor) = parse_version(proto).ok_or(Fail::Bad)?;
    let method = String::from_utf8_lossy(method).into_owned();
    let authority = method == "CONNECT" && !target.starts_with(b"/");
    let raw = if authority {
        [b"http://", target].concat()
    } else {
        target.to_vec()
    };
    let url = url::parse_request_uri(&raw).map_err(|_| Fail::Bad)?;
    let force_query =
        !authority && raw.ends_with(b"?") && raw.iter().filter(|&&c| c == b'?').count() == 1;
    let absolute = (!authority && !url.host.is_empty()).then(|| {
        let scheme = raw
            .iter()
            .position(|&c| c == b':')
            .map(|i| raw[..i].to_ascii_lowercase())
            .unwrap();
        format!(
            "{}://{}",
            String::from_utf8_lossy(&scheme),
            String::from_utf8_lossy(&url.host)
        )
    });
    let headers = read_mime(conn, deadline, MAX_HEADER_VALUES)
        .await
        .map_err(|e| match e {
            Ok(e) => io(e),
            Err(f) => f,
        })?;
    let mut head = Head {
        method,
        request_uri: target.to_vec(),
        major,
        minor,
        host: url.host.clone(),
        url,
        force_query,
        absolute,
        headers,
        close: false,
        framing: Framing::Empty,
        h2_upgrade: false,
    };
    if head.values("Host").len() > 1 {
        return Err(Fail::Bad);
    }
    if head.host.is_empty() {
        head.host = head.get("Host").unwrap_or_default().to_vec();
    }
    if head.get("Pragma") == Some(b"no-cache") && head.get("Cache-Control").is_none() {
        head.headers
            .push(("Cache-Control".into(), b"no-cache".to_vec()));
    }
    let connection = head.values("Connection");
    let has_close = values_contain_token(&connection, b"close");
    head.close = if major < 1 {
        true
    } else if major == 1 && minor == 0 {
        has_close || !values_contain_token(&connection, b"keep-alive")
    } else {
        has_close
    };
    let te: Vec<Vec<u8>> = head
        .values("Transfer-Encoding")
        .into_iter()
        .map(<[u8]>::to_vec)
        .collect();
    let mut chunked = false;
    if !te.is_empty() {
        head.remove("Transfer-Encoding");
        if head.at_least_11() {
            if te.len() != 1 || !te[0].eq_ignore_ascii_case(b"chunked") {
                return Err(Fail::UnsupportedTe);
            }
            chunked = true;
        }
    }
    let lens: Vec<Vec<u8>> = head
        .values("Content-Length")
        .into_iter()
        .map(<[u8]>::to_vec)
        .collect();
    let mut length = None;
    if !lens.is_empty() {
        let first = trim_string(&lens[0]).to_vec();
        if lens[1..].iter().any(|l| trim_string(l) != first) {
            return Err(Fail::Bad);
        }
        if lens.len() > 1 {
            head.remove("Content-Length");
            head.headers.push(("Content-Length".into(), first.clone()));
        }
        if first.is_empty() {
            return Err(Fail::Bad);
        }
        length = Some(
            std::str::from_utf8(&first)
                .ok()
                .filter(|s| s.bytes().all(|c| c.is_ascii_digit()))
                .and_then(|s| s.parse::<u64>().ok())
                .filter(|&n| n < 1 << 63)
                .ok_or(Fail::Bad)?,
        );
    }
    head.framing = if chunked {
        head.remove("Content-Length");
        Framing::Chunked {
            n: 0,
            check_end: false,
            excess: 0,
        }
    } else {
        match length {
            Some(n) if n > 0 => Framing::Length(n),
            _ => Framing::Empty,
        }
    };
    if chunked && let Some(values) = Some(head.values("Trailer")).filter(|v| !v.is_empty()) {
        let count: usize = values
            .iter()
            .map(|v| v.iter().filter(|&&c| c == b',').count() + 1)
            .sum();
        if count > MAX_HEADER_VALUES {
            return Err(Fail::TooLarge);
        }
        let bad = values.iter().any(|v| {
            v.split(|&c| c == b',').any(|k| {
                matches!(
                    canonical(trim_string(k)).as_str(),
                    "Transfer-Encoding" | "Trailer" | "Content-Length"
                )
            })
        });
        if bad {
            return Err(Fail::Bad);
        }
        head.remove("Trailer");
    }
    head.h2_upgrade = head.method == "PRI"
        && head.headers.is_empty()
        && head.url.path == b"*"
        && proto == b"HTTP/2.0";
    if head.h2_upgrade {
        head.close = true;
    }
    if !(major == 1 || head.method == "PRI" && major == 2 && minor == 0 && head.request_uri == b"*")
    {
        return Err(Fail::Status(505, "unsupported protocol version"));
    }
    let hosts = head.values("Host");
    if head.at_least_11() && hosts.is_empty() && !head.h2_upgrade && head.method != "CONNECT" {
        return Err(Fail::Status(400, "missing required Host header"));
    }
    if hosts.len() == 1 && !valid_host(hosts[0]) {
        return Err(Fail::Status(400, "malformed Host header"));
    }
    for (k, v) in &head.headers {
        if !k.bytes().all(is_token_byte) {
            return Err(Fail::Status(400, "invalid header name"));
        }
        if !v
            .iter()
            .all(|&c| c >= 0x20 && c != 0x7f || c == b'\t' || c == b' ')
        {
            return Err(Fail::Status(400, "invalid header value"));
        }
    }
    head.remove("Host");
    Ok(head)
}

async fn reply_error(conn: &Conn, fail: Fail) {
    const HEADERS: &str =
        "\r\nContent-Type: text/plain; charset=utf-8\r\nConnection: close\r\n\r\n";
    let text = match fail {
        Fail::Silent => return,
        Fail::TooLarge => {
            let e = "431 Request Header Fields Too Large";
            let _ = conn
                .write(format!("HTTP/1.1 {e}{HEADERS}{e}").as_bytes())
                .await;
            close_write_and_wait(conn).await;
            return;
        }
        Fail::UnsupportedTe => {
            format!("HTTP/1.1 501 Not Implemented{HEADERS}Unsupported transfer encoding")
        }
        Fail::Status(code, text) => {
            let e = format!("{code} {}: {text}", out::status_text(code));
            format!("HTTP/1.1 {e}{HEADERS}{e}")
        }
        Fail::Bad => format!("HTTP/1.1 400 Bad Request{HEADERS}400 Bad Request"),
    };
    let _ = conn.write(text.as_bytes()).await;
}

async fn close_write_and_wait(conn: &Conn) {
    conn.shutdown_write().await;
    tokio::time::sleep(Duration::from_millis(500)).await;
}

/// The request body handed to handlers; it reads from the connection on demand.
struct ReqBody {
    conn: Arc<Conn>,
    generation: u64,
    exact: Option<u64>,
}

fn body_error(text: impl Into<String>) -> axum::Error {
    let text = text.into();
    let kind = if text == TIMEOUT {
        io::ErrorKind::TimedOut
    } else {
        io::ErrorKind::Other
    };
    axum::Error::new(io::Error::new(kind, text))
}

const TIMEOUT: &str = "i/o timeout";

/// The handler stopped reading a short Content-Length body before its early end, which the
/// connection then finds while discarding the rest.
pub fn stop_before_short_end() {
    let _ = CURRENT.try_with(|conn| {
        let mut rd = conn.rd.guard();
        if matches!(rd.body.framing, Framing::Length(n) if n > 0) && rd.body.saw_eof {
            rd.body.saw_eof = false;
            rd.body.error = Some("unexpected EOF".into());
        }
    });
}

/// Whether a request body read failed on the connection's read deadline.
pub fn timed_out(e: &axum::Error) -> bool {
    cause(e).is_some_and(|e| e.kind() == io::ErrorKind::TimedOut)
}

/// The text of the error Go's body reader returned, as a handler that echoes it shows it.
pub fn reason(e: &axum::Error) -> String {
    cause(e).map_or_else(|| e.to_string(), |e| e.to_string())
}

fn cause(e: &axum::Error) -> Option<&io::Error> {
    let mut cause = std::error::Error::source(e);
    while let Some(e) = cause {
        if let Some(e) = e.downcast_ref::<io::Error>() {
            return Some(e);
        }
        cause = e.source();
    }
    None
}

impl http_body::Body for ReqBody {
    type Data = Bytes;
    type Error = axum::Error;
    fn poll_frame(
        self: Pin<&mut Self>,
        cx: &mut Context<'_>,
    ) -> Poll<Option<Result<http_body::Frame<Bytes>, axum::Error>>> {
        let generation = self.generation;
        let conn = self.conn.clone();
        let mut rd = conn.rd.guard();
        if rd.body.generation != generation || rd.body.closed {
            return Poll::Ready(Some(Err(body_error("http: invalid Read on closed Body"))));
        }
        if let Continue::Wanted | Continue::Writing(_) = rd.body.cont {
            const LINE: &[u8] = b"HTTP/1.1 100 Continue\r\n\r\n";
            let mut wr = conn.wr.guard();
            loop {
                let done = match rd.body.cont {
                    Continue::Writing(n) => n,
                    _ => 0,
                };
                if done == LINE.len() {
                    rd.body.cont = Continue::Done;
                    break;
                }
                match Pin::new(&mut *wr).poll_write(cx, &LINE[done..]) {
                    Poll::Pending => {
                        rd.body.cont = Continue::Writing(done);
                        return Poll::Pending;
                    }
                    Poll::Ready(Ok(n)) if n > 0 => rd.body.cont = Continue::Writing(done + n),
                    Poll::Ready(_) => {
                        rd.body.cont = Continue::Done;
                        break;
                    }
                }
            }
        }
        poll_body(&mut rd, cx, 64 << 10).map(|r| match r {
            Ok(Some(data)) => Some(Ok(http_body::Frame::data(data))),
            Ok(None) => None,
            Err(e) => Some(Err(body_error(e))),
        })
    }
    fn size_hint(&self) -> http_body::SizeHint {
        self.exact.map_or_else(
            http_body::SizeHint::default,
            http_body::SizeHint::with_exact,
        )
    }
}

/// One read of the request body: data, its end, or the error Go's body reader returns.
fn poll_body(rd: &mut Rd, cx: &mut Context<'_>, max: usize) -> Poll<Result<Option<Bytes>, String>> {
    if let Some(e) = &rd.body.error {
        return Poll::Ready(Err(e.clone()));
    }
    if rd.body.saw_eof {
        return Poll::Ready(Ok(None));
    }
    let result = ready!(poll_framed(rd, cx, max));
    match &result {
        Ok(None) => rd.body.saw_eof = true,
        // body.readLocked marks a short Content-Length body as at EOF: later reads return EOF.
        Err(e) if matches!(rd.body.framing, Framing::Length(_)) && e == "unexpected EOF" => {
            rd.body.saw_eof = true
        }
        Err(e) => rd.body.error = Some(e.clone()),
        Ok(Some(_)) => {}
    }
    if let (Ok(Some(_)), Framing::Length(0)) = (&result, &rd.body.framing) {
        rd.body.saw_eof = true;
    }
    Poll::Ready(result)
}

fn unexpected_eof(e: ReadErr) -> String {
    match e {
        ReadErr::Eof => "unexpected EOF",
        ReadErr::Timeout => TIMEOUT,
        ReadErr::Io => "read error",
    }
    .into()
}

fn poll_need(rd: &mut Rd, cx: &mut Context<'_>, max: usize) -> Poll<Result<(), String>> {
    match ready!(rd.poll_fill(cx, max)) {
        Ok(0) => Poll::Ready(Err(unexpected_eof(ReadErr::Eof))),
        Ok(_) => Poll::Ready(Ok(())),
        Err(e) => Poll::Ready(Err(unexpected_eof(e))),
    }
}

fn poll_framed(
    rd: &mut Rd,
    cx: &mut Context<'_>,
    max: usize,
) -> Poll<Result<Option<Bytes>, String>> {
    loop {
        match rd.body.framing {
            Framing::Empty => return Poll::Ready(Ok(None)),
            Framing::Length(0) => return Poll::Ready(Ok(None)),
            Framing::Length(n) => {
                if rd.buffered().is_empty() {
                    ready!(poll_need(rd, cx, max))?;
                }
                let k = rd
                    .buffered()
                    .len()
                    .min(usize::try_from(n).unwrap_or(usize::MAX));
                rd.body.framing = Framing::Length(n - k as u64);
                return Poll::Ready(Ok(Some(Bytes::from(rd.take(k)))));
            }
            Framing::Chunked {
                n,
                check_end,
                excess,
            } => {
                if check_end {
                    if rd.buffered().len() < 2 {
                        ready!(poll_need(rd, cx, max))?;
                        continue;
                    }
                    if &rd.buffered()[..2] != b"\r\n" {
                        return Poll::Ready(Err("malformed chunked encoding".into()));
                    }
                    rd.consume(2);
                    rd.body.framing = Framing::Chunked {
                        n,
                        check_end: false,
                        excess,
                    };
                    continue;
                }
                if n == 0 {
                    let data = rd.buffered();
                    let window = &data[..data.len().min(4096)];
                    let Some(end) = window.iter().position(|&c| c == b'\n') else {
                        if data.len() >= 4096 {
                            return Poll::Ready(Err("header line too long".into()));
                        }
                        ready!(poll_need(rd, cx, 4096))?;
                        continue;
                    };
                    let line = rd.take(end + 1);
                    let cr = line.iter().position(|&c| c == b'\r');
                    match cr {
                        None => return Poll::Ready(Err("chunked line ends with bare LF".into())),
                        Some(i) if i != line.len() - 2 => {
                            return Poll::Ready(Err("invalid CR in chunked line".into()));
                        }
                        _ => {}
                    }
                    let line = &line[..line.len() - 2];
                    if line.len() >= 4096 {
                        return Poll::Ready(Err("header line too long".into()));
                    }
                    let mut excess = excess + line.len() as i64 + 2;
                    let mut line = line;
                    while let [rest @ .., b' ' | b'\t'] = line {
                        line = rest;
                    }
                    let line = &line[..line.iter().position(|&c| c == b';').unwrap_or(line.len())];
                    if line.is_empty() {
                        return Poll::Ready(Err("empty hex number for chunk length".into()));
                    }
                    let mut size = 0u64;
                    for (i, &b) in line.iter().enumerate() {
                        let Some(d) = (b as char).to_digit(16) else {
                            return Poll::Ready(Err("invalid byte in chunk length".into()));
                        };
                        if i == 16 {
                            return Poll::Ready(Err("http chunk length too large".into()));
                        }
                        size = size << 4 | d as u64;
                    }
                    excess = (excess - 16 - 2 * size as i64).max(0);
                    if excess > 16 * 1024 {
                        return Poll::Ready(Err(
                            "chunked encoding contains too much non-data".into()
                        ));
                    }
                    if size == 0 {
                        ready!(poll_trailer(rd, cx))?;
                        rd.body.framing = Framing::Empty;
                        return Poll::Ready(Ok(None));
                    }
                    rd.body.framing = Framing::Chunked {
                        n: size,
                        check_end: false,
                        excess,
                    };
                    continue;
                }
                if rd.buffered().is_empty() {
                    ready!(poll_need(rd, cx, max))?;
                }
                let k = rd
                    .buffered()
                    .len()
                    .min(usize::try_from(n).unwrap_or(usize::MAX));
                rd.body.framing = Framing::Chunked {
                    n: n - k as u64,
                    check_end: n == k as u64,
                    excess,
                };
                return Poll::Ready(Ok(Some(Bytes::from(rd.take(k)))));
            }
        }
    }
}

fn poll_trailer(rd: &mut Rd, cx: &mut Context<'_>) -> Poll<Result<(), String>> {
    loop {
        let data = rd.buffered();
        if data.starts_with(b"\r\n") {
            rd.consume(2);
            return Poll::Ready(Ok(()));
        }
        let window = &data[..data.len().min(4096)];
        if let Some(end) = window.windows(4).position(|w| w == b"\r\n\r\n") {
            let block = rd.take(end + 4);
            let mut count = 0;
            for line in block[..end].split(|&c| c == b'\n') {
                let line = trim(line.strip_suffix(b"\r").unwrap_or(line));
                let ok = line.iter().position(|&c| c == b':').is_some_and(|i| {
                    canonical_key(&line[..i]).is_some()
                        && line[i + 1..].iter().all(|&c| valid_value_byte(c))
                });
                count += 1;
                if !ok || count > MAX_HEADER_VALUES {
                    return Poll::Ready(Err("malformed MIME header line".into()));
                }
            }
            return Poll::Ready(Ok(()));
        }
        if data.len() >= 4096 {
            return Poll::Ready(Err(
                "http: suspiciously long trailer after chunked body".into()
            ));
        }
        match ready!(rd.poll_fill(cx, 4096)) {
            Ok(n) if n > 0 => {}
            _ if rd.buffered().len() < 2 => {
                return Poll::Ready(Err("http: unexpected EOF reading trailer".into()));
            }
            _ => {
                return Poll::Ready(Err(
                    "http: suspiciously long trailer after chunked body".into()
                ));
            }
        }
    }
}

/// Body.Close with doEarlyClose: read up to 256 KB looking for the end so the connection can be
/// reused. Returns false when the body was given up on.
async fn discard(conn: &Conn, deadline: Instant) -> bool {
    {
        let mut rd = conn.rd.guard();
        if rd.body.closed {
            return !rd.body.early_close;
        }
        rd.body.closed = true;
        if rd.body.saw_eof || rd.body.closing {
            return true;
        }
        if let Framing::Length(n) = rd.body.framing
            && n > POST_HANDLER_READ
        {
            rd.body.early_close = true;
            return false;
        }
    }
    let mut read = 0u64;
    let finished = tokio::time::timeout_at(
        deadline,
        poll_fn(|cx| {
            let mut rd = conn.rd.guard();
            loop {
                match ready!(poll_body(&mut rd, cx, 64 << 10)) {
                    Ok(Some(data)) => {
                        read += data.len() as u64;
                        if read > POST_HANDLER_READ {
                            return Poll::Ready(false);
                        }
                    }
                    Ok(None) => return Poll::Ready(true),
                    Err(_) => return Poll::Ready(false),
                }
            }
        }),
    )
    .await
    .unwrap_or(false);
    let mut rd = conn.rd.guard();
    rd.body.early_close = !finished;
    finished
}

pub(crate) struct Exchange {
    conn: Arc<Conn>,
    method: String,
    major: u8,
    minor: u8,
    wants10_keep_alive: bool,
    wants_close: bool,
    expect_continue: bool,
    content_length: i64,
    deadline: Instant,
    keep_alives: bool,
}

async fn serve_conn<S>(
    rd: OwnedReadHalf,
    wr: OwnedWriteHalf,
    peer: SocketAddr,
    service: S,
    mut stop: watch::Receiver<bool>,
) where
    S: tower::Service<http::Request<Body>, Response = Response, Error = std::convert::Infallible>
        + Clone,
{
    let conn = Arc::new(Conn {
        rd: Mutex::new(Rd {
            io: rd,
            buf: Vec::with_capacity(4096),
            pos: 0,
            deadline: None,
            remain: u64::MAX,
            eof: false,
            failed: false,
            body: BodyState::default(),
        }),
        wr: Mutex::new(wr),
        failure: Mutex::default(),
    });
    let mut last_method = String::new();
    let mut header_deadline = Instant::now() + READ_HEADER_TIMEOUT;
    let mut generation = 0;
    loop {
        let t0 = Instant::now();
        let head = tokio::select! {
            head = read_request(&conn, header_deadline, last_method == "POST") => head,
            _ = stop.wait_for(|s| *s) => return,
        };
        if *stop.borrow() {
            return;
        }
        let mut head = match head {
            Ok(head) => head,
            Err(fail) => return reply_error(&conn, fail).await,
        };
        last_method = head.method.clone();
        generation += 1;
        let content_length = match head.framing {
            Framing::Empty => 0,
            Framing::Length(n) => n as i64,
            Framing::Chunked { .. } => -1,
        };
        let expect = head.get("Expect").map(<[u8]>::to_vec);
        let exact = match head.framing {
            Framing::Empty => Some(0),
            Framing::Length(n) => Some(n),
            Framing::Chunked { .. } => None,
        };
        let deadline = t0 + READ_TIMEOUT;
        {
            let mut rd = conn.rd.guard();
            rd.body = BodyState {
                generation,
                framing: std::mem::take(&mut head.framing),
                closing: head.close,
                ..Default::default()
            };
            rd.set_deadline(Some(deadline));
        }
        let mut exchange = Exchange {
            conn: conn.clone(),
            method: head.method.clone(),
            major: head.major,
            minor: head.minor,
            wants10_keep_alive: head.major == 1
                && head.minor == 0
                && has_token(head.get("Connection").unwrap_or_default(), b"keep-alive"),
            wants_close: head.close
                || has_token(head.get("Connection").unwrap_or_default(), b"close"),
            expect_continue: false,
            content_length,
            deadline,
            keep_alives: !*stop.borrow(),
        };
        match &expect {
            Some(e) if has_token(e, b"100-continue") => {
                if head.at_least_11() && content_length != 0 {
                    exchange.expect_continue = true;
                    conn.rd.guard().body.cont = Continue::Wanted;
                }
            }
            Some(e) if !e.is_empty() => {
                exchange.wants_close = true;
                let mut response = http::Response::new(Body::empty());
                *response.status_mut() = http::StatusCode::EXPECTATION_FAILED;
                response
                    .headers_mut()
                    .insert("connection", HeaderValue::from_static("close"));
                exchange.respond(response, None).await;
                return;
            }
            _ => {}
        }
        let global_options = head.method == "OPTIONS" && head.request_uri == b"*";
        let request = if global_options {
            None
        } else {
            match build_request(&head, peer, &conn, generation, exact) {
                Some(r) => Some(r),
                None => return reply_error(&conn, Fail::Bad).await,
            }
        };
        let reuse = match request {
            None => exchange.global_options().await,
            Some(request) => {
                let gz = (!out::plain(&head.url.path))
                    .then(|| out::Encoding::select(&head.method, head.get("Accept-Encoding")));
                // GuardBodyReads arms 30 seconds for a body, and lifts the deadline without one.
                conn.rd.guard().set_deadline(
                    (content_length != 0).then(|| Instant::now() + Duration::from_secs(30)),
                );
                let response = CURRENT
                    .scope(conn.clone(), service.clone().oneshot(request))
                    .await
                    .unwrap_or_else(|e| match e {});
                exchange.respond(response, gz).await
            }
        };
        if !reuse {
            return;
        }
        if *stop.borrow() {
            return;
        }
        conn.rd.guard().set_deadline(None);
        let idle = Instant::now() + IDLE_TIMEOUT;
        let ready = tokio::select! {
            ready = async {
                loop {
                    if conn.rd.guard().buffered().len() >= 4 {
                        return true;
                    }
                    if !matches!(conn.fill(4096, idle).await, Ok(n) if n > 0) {
                        return false;
                    }
                }
            } => ready,
            _ = stop.wait_for(|s| *s) => false,
        };
        if !ready {
            return;
        }
        header_deadline = Instant::now() + READ_HEADER_TIMEOUT;
    }
}

fn build_request(
    head: &Head,
    peer: SocketAddr,
    conn: &Arc<Conn>,
    generation: u64,
    exact: Option<u64>,
) -> Option<http::Request<Body>> {
    let mut uri = match &head.url.path[..] {
        b"" => "/".into(),
        b"*" => "*".into(),
        path => url::escape(path, url::PATH),
    };
    // http::Uri holds at most 65534 bytes; the handlers see Go's full target through `Target`.
    uri.truncate(65534);
    if !head.url.raw_query.is_empty() && uri.len() < 65534 {
        uri.push('?');
        for &c in &head.url.raw_query {
            if c.is_ascii_graphic()
                && !matches!(
                    c,
                    b'"' | b'#' | b'<' | b'>' | b'\\' | b'^' | b'`' | b'{' | b'|' | b'}'
                )
            {
                uri.push(c as char)
            } else {
                uri.push_str(&format!("%{c:02X}"))
            }
        }
        if uri.len() > 65534 {
            let q = uri.find('?').unwrap();
            let cut = uri[q..65535].rfind('&').map_or(q, |i| q + i);
            uri.truncate(cut);
        }
    }
    let body = Body::new(ReqBody {
        conn: conn.clone(),
        generation,
        exact,
    });
    let mut request = http::Request::new(body);
    *request.method_mut() = http::Method::from_bytes(head.method.as_bytes()).ok()?;
    *request.uri_mut() = uri.parse().ok()?;
    *request.version_mut() = if head.major == 1 && head.minor == 0 {
        http::Version::HTTP_10
    } else {
        http::Version::HTTP_11
    };
    let headers: &mut HeaderMap = request.headers_mut();
    if !head.host.is_empty() {
        headers.append(
            http::header::HOST,
            HeaderValue::from_bytes(&head.host).ok()?,
        );
    }
    for (k, v) in &head.headers {
        headers.append(
            HeaderName::from_bytes(k.as_bytes()).ok()?,
            HeaderValue::from_bytes(v).ok()?,
        );
    }
    let extensions = request.extensions_mut();
    extensions.insert(ConnectInfo(peer));
    extensions.insert(Target {
        url: head.url.clone(),
        origin: head.absolute.clone().unwrap_or_default(),
        force_query: head.force_query,
    });
    Some(request)
}
