//! An HTTP client for the one server that all statements go to. The thread that waits for an answer talks
//! to the server itself, on a connection that is kept for the next statement.

use std::{
    fmt,
    io::{self, ErrorKind, IoSlice, Read, Write},
    mem::MaybeUninit,
    net::{SocketAddr, TcpStream},
    sync::{Arc, Mutex},
    time::{Duration, Instant},
};

use base64::{Engine, engine::general_purpose::STANDARD};
use rustls::{ClientConfig, ClientConnection, RootCertStore, StreamOwned, pki_types::ServerName};
use socket2::{SockRef, TcpKeepalive};
use url::{Url, form_urlencoded};

use crate::unwind::Lock;

const CONNECT_TIMEOUT: Duration = Duration::from_secs(10);
/// How long an address may take while there are others: one of a network that leads nowhere does not
/// hold up the rest.
const NEXT_ADDRESS: Duration = Duration::from_millis(300);
/// Shorter than ClickHouse keeps an idle connection (10 seconds in older versions), so an insert is
/// never written to one the server has just closed.
const IDLE_TIMEOUT: Duration = Duration::from_secs(5);
/// How a server that is gone without a goodbye is noticed while a statement runs.
const PROBE_EVERY: Duration = Duration::from_secs(15);
const PROBES: u32 = 3;
const UNACKNOWLEDGED: Duration = Duration::from_secs(30);

const BUFFER: usize = 16 << 10;
/// The longest head of an answer.
const MAX_HEAD: usize = 64 << 10;
const MAX_HEADERS: usize = 64;

#[derive(Debug)]
pub struct Error {
    message: String,
    /// Nobody was listening, so nothing was sent.
    pub is_refused: bool,
}

impl fmt::Display for Error {
    fn fmt(&self, f: &mut fmt::Formatter) -> fmt::Result {
        f.write_str(&self.message)
    }
}

fn failed(what: &str, error: &io::Error) -> Error {
    let message = if is_timeout(error) {
        format!("{what}: timed out")
    } else {
        format!("{what}: {error}")
    };
    Error {
        message,
        is_refused: false,
    }
}

fn is_timeout(error: &io::Error) -> bool {
    // A socket with a time limit answers `WouldBlock` once it is over.
    matches!(error.kind(), ErrorKind::TimedOut | ErrorKind::WouldBlock)
}

pub struct Client {
    url: Url,
    /// For `https`.
    tls: Option<(Arc<ClientConfig>, ServerName<'static>)>,
    /// What every request starts with, up to its own parameters.
    target: Vec<u8>,
    /// What follows them, up to the headers of the request.
    headers: Vec<u8>,
    /// The connections nobody uses, the last used one at the end.
    idle: Mutex<Vec<(Instant, Connection)>>,
}

/// What a statement is sent with.
pub struct Request<'a> {
    /// The parameters of the URL, besides those of every request.
    pub params: &'a [(String, String)],
    pub settings: &'a [(&'a str, &'a str)],
    pub is_packed: bool,
    pub body: &'a [&'a [u8]],
    /// How long the answer may take, and then each part of its body.
    pub timeout: Duration,
}

impl Client {
    /// A client that sends `params` with every request.
    pub fn new(
        url: &str,
        user: &str,
        password: &str,
        params: &[(&str, &str)],
    ) -> anyhow::Result<Self> {
        let url = Url::parse(url)?;
        let host = url
            .host()
            .ok_or_else(|| anyhow::anyhow!("no host in {url}"))?;
        let tls = match url.scheme() {
            "http" => None,
            "https" => {
                let name = match &host {
                    url::Host::Domain(name) => ServerName::try_from((*name).to_owned())?,
                    url::Host::Ipv4(address) => ServerName::from(std::net::IpAddr::from(*address)),
                    url::Host::Ipv6(address) => ServerName::from(std::net::IpAddr::from(*address)),
                };
                Some((Arc::new(tls_config()?), name))
            }
            scheme => anyhow::bail!("ClickHouse is not reached over {scheme}"),
        };
        let mut target = format!("POST {}?", url.path()).into_bytes();
        if let Some(query) = url.query().filter(|query| !query.is_empty()) {
            target.extend(query.as_bytes());
            target.push(b'&');
        }
        for (name, value) in params {
            add_param(&mut target, name, value);
        }
        let port = url.port().map(|port| format!(":{port}"));
        let credentials = STANDARD.encode(format!("{user}:{password}"));
        let headers = format!(
            " HTTP/1.1\r\nhost: {host}{}\r\nauthorization: Basic {credentials}\r\naccept: */*\r\naccept-encoding: lz4\r\n",
            port.unwrap_or_default(),
        );
        Ok(Self {
            url,
            tls,
            target,
            headers: headers.into_bytes(),
            idle: Mutex::default(),
        })
    }

    pub fn send(self: &Arc<Self>, request: &Request) -> Result<Response, Error> {
        let mut connection = match self.waiting() {
            Some(connection) => connection,
            None => self.connect().map_err(|error| Error {
                message: format!("cannot connect: {error}"),
                is_refused: !is_timeout(&error),
            })?,
        };
        let head = self.head(request);
        let until = Instant::now() + request.timeout;
        let sent = connection.write(&head, request.body, until);
        // A server that has seen enough answers without reading the rest.
        let head = connection.read_head(until);
        let head = match (head, sent) {
            (Ok(head), _) => head,
            (Err(_), Err(error)) => return Err(failed("sending a request failed", &error)),
            (Err(error), Ok(())) => return Err(failed("no answer", &error)),
        };
        Ok(Response {
            status: head.status,
            exception_code: head.exception_code,
            is_packed: head.is_packed,
            body: Body {
                client: self.clone(),
                connection: Some(connection),
                rest: head.rest,
                is_kept: head.is_kept,
                timeout: request.timeout,
            },
        })
    }

    fn head(&self, request: &Request) -> Vec<u8> {
        let mut head = Vec::with_capacity(self.target.len() + self.headers.len() + 512);
        head.extend(&self.target);
        for (name, value) in request.params {
            add_param(&mut head, name, value);
        }
        for (name, value) in request.settings {
            add_param(&mut head, name, value);
        }
        head.pop();
        head.extend(&self.headers);
        if request.is_packed {
            head.extend(b"content-encoding: lz4\r\n");
        }
        let length: usize = request.body.iter().map(|part| part.len()).sum();
        head.extend(format!("content-length: {length}\r\n\r\n").as_bytes());
        head
    }

    /// A kept connection that the server has not closed since.
    fn waiting(&self) -> Option<Connection> {
        loop {
            let (since, connection) = self.idle.guard().pop()?;
            if since.elapsed() < IDLE_TIMEOUT && connection.is_quiet() {
                return Some(connection);
            }
        }
    }

    fn keep(&self, connection: Connection) {
        let now = Instant::now();
        let mut idle = self.idle.guard();
        let over = idle.partition_point(|(since, _)| now - *since >= IDLE_TIMEOUT);
        let closed: Vec<_> = idle.drain(..over).collect();
        idle.push((now, connection));
        drop(idle);
        drop(closed);
    }

    fn connect(&self) -> io::Result<Connection> {
        let until = Instant::now() + CONNECT_TIMEOUT;
        let addresses = self.url.socket_addrs(|| None)?;
        let mut stream = reach(&addresses, until)?;
        stream.set_nodelay(true)?;
        let probes = TcpKeepalive::new()
            .with_time(PROBE_EVERY)
            .with_interval(PROBE_EVERY)
            .with_retries(PROBES);
        let socket = SockRef::from(&stream);
        socket.set_tcp_keepalive(&probes)?;
        #[cfg(any(target_os = "linux", target_os = "android"))]
        socket.set_tcp_user_timeout(Some(UNACKNOWLEDGED))?;
        let stream = match &self.tls {
            None => Stream::Plain(stream),
            Some((config, name)) => {
                let mut session = ClientConnection::new(config.clone(), name.clone())
                    .map_err(io::Error::other)?;
                while session.is_handshaking() {
                    let left = time_left(until)?;
                    stream.set_read_timeout(Some(left))?;
                    stream.set_write_timeout(Some(left))?;
                    session.complete_io(&mut stream)?;
                }
                Stream::Secure(Box::new(StreamOwned::new(session, stream)))
            }
        };
        Ok(Connection {
            stream,
            limits: [None; 2],
            buffer: vec![0; BUFFER].into(),
            start: 0,
            end: 0,
        })
    }
}

fn add_param(target: &mut Vec<u8>, name: &str, value: &str) {
    target.extend(name.as_bytes());
    target.push(b'=');
    for part in form_urlencoded::byte_serialize(value.as_bytes()) {
        target.extend(part.as_bytes());
    }
    target.push(b'&');
}

/// The authorities of the system, and those a browser would know.
#[expect(deprecated)] // As `reqwest` does for every other server: there is no other cryptography in the binary.
fn tls_config() -> anyhow::Result<ClientConfig> {
    let mut roots = RootCertStore::empty();
    roots.extend(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
    roots.add_parsable_certificates(rustls_native_certs::load_native_certs().certs);
    let provider = Arc::new(rustls::crypto::ring::default_provider());
    let config = ClientConfig::builder_with_provider(provider)
        .with_safe_default_protocol_versions()?
        .with_root_certificates(roots)
        .with_no_client_auth();
    Ok(config)
}

fn time_left(until: Instant) -> io::Result<Duration> {
    let left = until.saturating_duration_since(Instant::now());
    if left.is_zero() {
        return Err(ErrorKind::TimedOut.into());
    }
    Ok(left)
}

/// The first address that answers. Each gets a moment, and then those that said nothing share the rest.
fn reach(addresses: &[SocketAddr], until: Instant) -> io::Result<TcpStream> {
    if let [only] = addresses {
        return TcpStream::connect_timeout(only, time_left(until)?);
    }
    let mut last = io::Error::new(ErrorKind::NotFound, "the host has no address");
    let mut silent = vec![];
    for address in addresses {
        match TcpStream::connect_timeout(address, time_left(until)?.min(NEXT_ADDRESS)) {
            Ok(stream) => return Ok(stream),
            Err(error) => {
                if is_timeout(&error) {
                    silent.push(address);
                }
                last = error;
            }
        }
    }
    for (address, sharing) in silent.iter().zip((1..=silent.len() as u32).rev()) {
        match TcpStream::connect_timeout(address, time_left(until)? / sharing) {
            Ok(stream) => return Ok(stream),
            Err(error) => last = error,
        }
    }
    Err(last)
}

enum Stream {
    Plain(TcpStream),
    Secure(Box<StreamOwned<ClientConnection, TcpStream>>),
}

impl Stream {
    fn socket(&self) -> &TcpStream {
        match self {
            Self::Plain(stream) => stream,
            Self::Secure(stream) => stream.get_ref(),
        }
    }
}

struct Connection {
    stream: Stream,
    /// What reading and writing may take, as the socket was last told.
    limits: [Option<Duration>; 2],
    buffer: Box<[u8]>,
    /// What of the buffer is not read yet.
    start: usize,
    end: usize,
}

/// What the head of an answer says.
struct Head {
    status: u16,
    exception_code: Option<String>,
    is_packed: bool,
    is_kept: bool,
    rest: Rest,
}

impl Connection {
    /// Whether the server has sent nothing since the last answer, not even that it closed the connection.
    fn is_quiet(&self) -> bool {
        let mut byte = [MaybeUninit::uninit()];
        let flags = libc::MSG_PEEK | libc::MSG_DONTWAIT;
        let seen = SockRef::from(self.stream.socket()).recv_with_flags(&mut byte, flags);
        self.start == self.end && seen.is_err_and(|error| error.kind() == ErrorKind::WouldBlock)
    }

    /// Limits how long the socket waits: `at` is 0 for reading and 1 for writing. Most statements have
    /// the same long time, so that is rounded to say it only once.
    fn limit(&mut self, at: usize, left: Duration) -> io::Result<()> {
        let limit = match left.as_secs() {
            0..10 => left,
            seconds => Duration::from_secs(seconds + 1),
        };
        if self.limits[at] != Some(limit) {
            let socket = self.stream.socket();
            match at {
                0 => socket.set_read_timeout(Some(limit))?,
                _ => socket.set_write_timeout(Some(limit))?,
            }
            self.limits[at] = Some(limit);
        }
        Ok(())
    }

    fn write(&mut self, head: &[u8], body: &[&[u8]], until: Instant) -> io::Result<()> {
        let parts = body.iter().copied().filter(|part| !part.is_empty());
        let mut parts: Vec<_> = [head].into_iter().chain(parts).map(IoSlice::new).collect();
        let mut parts = &mut parts[..];
        while !parts.is_empty() {
            self.limit(1, time_left(until)?)?;
            let written = match &mut self.stream {
                Stream::Plain(stream) => stream.write_vectored(parts),
                Stream::Secure(stream) => stream.write_vectored(parts),
            };
            match written {
                Ok(0) => return Err(ErrorKind::WriteZero.into()),
                Ok(count) => IoSlice::advance_slices(&mut parts, count),
                Err(error) if error.kind() == ErrorKind::Interrupted => {}
                Err(error) => return Err(error),
            }
        }
        match &mut self.stream {
            Stream::Plain(_) => Ok(()),
            Stream::Secure(stream) => stream.flush(),
        }
    }

    /// Reads into the buffer, which has nothing left to read or needs more behind it.
    fn fill(&mut self) -> io::Result<usize> {
        if self.start > 0 {
            self.buffer.copy_within(self.start..self.end, 0);
            (self.start, self.end) = (0, self.end - self.start);
        }
        if self.end == self.buffer.len() {
            let mut longer = vec![0; 2 * self.end];
            longer[..self.end].copy_from_slice(&self.buffer);
            self.buffer = longer.into();
        }
        let count = receive(&mut self.stream, &mut self.buffer[self.end..])?;
        self.end += count;
        Ok(count)
    }

    /// What `parse` makes of the start of the buffer, which tells how much of it that was. Reads on as
    /// long as it needs more.
    fn parse<T>(
        &mut self,
        longest: usize,
        mut before: impl FnMut(&mut Self) -> io::Result<()>,
        parse: impl Fn(&[u8]) -> io::Result<Option<(T, usize)>>,
    ) -> io::Result<T> {
        loop {
            if let Some((parsed, length)) = parse(&self.buffer[self.start..self.end])? {
                self.start += length;
                return Ok(parsed);
            }
            if self.end - self.start >= longest {
                return Err(invalid("too long"));
            }
            before(self)?;
            if self.fill()? == 0 {
                return Err(cut_off());
            }
        }
    }

    fn read_head(&mut self, until: Instant) -> io::Result<Head> {
        loop {
            let limit = |connection: &mut Self| connection.limit(0, time_left(until)?);
            let head = self.parse(MAX_HEAD, limit, parse_head)?;
            // Something like "100 Continue" comes before the answer.
            if head.status >= 200 {
                return Ok(head);
            }
        }
    }

    /// Some of the body, at most `most` bytes.
    fn read(&mut self, out: &mut [u8], most: u64) -> io::Result<usize> {
        let most = usize::try_from(most).unwrap_or(usize::MAX).min(out.len());
        let out = &mut out[..most];
        if self.start == self.end {
            if out.len() >= self.buffer.len() {
                return receive(&mut self.stream, out);
            }
            self.fill()?;
        }
        let count = out.len().min(self.end - self.start);
        out[..count].copy_from_slice(&self.buffer[self.start..][..count]);
        self.start += count;
        Ok(count)
    }
}

fn receive(stream: &mut Stream, out: &mut [u8]) -> io::Result<usize> {
    loop {
        let read = match stream {
            Stream::Plain(stream) => stream.read(out),
            Stream::Secure(stream) => stream.read(out),
        };
        match read {
            Err(error) if error.kind() == ErrorKind::Interrupted => {}
            read => return read,
        }
    }
}

/// Not `UnexpectedEof`, which the decoder of lz4 takes for the end of its input.
fn cut_off() -> io::Error {
    io::Error::new(
        ErrorKind::ConnectionAborted,
        "the server closed the connection",
    )
}

fn invalid(what: &str) -> io::Error {
    let message = format!("the server did not answer in HTTP: {what}");
    io::Error::new(ErrorKind::InvalidData, message)
}

fn parse_head(bytes: &[u8]) -> io::Result<Option<(Head, usize)>> {
    let mut headers = [httparse::EMPTY_HEADER; MAX_HEADERS];
    let mut answer = httparse::Response::new(&mut headers);
    let length = match answer.parse(bytes) {
        Ok(httparse::Status::Complete(length)) => length,
        Ok(httparse::Status::Partial) => return Ok(None),
        Err(error) => return Err(invalid(&error.to_string())),
    };
    let status = answer.code.unwrap_or_default();
    let mut head = Head {
        status,
        exception_code: None,
        is_packed: false,
        is_kept: answer.version == Some(1),
        rest: Rest::UntilClosed,
    };
    for header in answer.headers {
        let value = std::str::from_utf8(header.value).unwrap_or_default().trim();
        let is = |name: &str| header.name.eq_ignore_ascii_case(name);
        if is("content-length") && head.rest != Rest::Chunks {
            let length = value.parse().map_err(|_| invalid("content-length"))?;
            head.rest = Rest::Bytes(length);
        } else if is("transfer-encoding") && value.eq_ignore_ascii_case("chunked") {
            head.rest = Rest::Chunks;
        } else if is("connection") {
            head.is_kept = !value.eq_ignore_ascii_case("close");
        } else if is("content-encoding") {
            head.is_packed = value.eq_ignore_ascii_case("lz4");
        } else if is("x-clickhouse-exception-code") {
            head.exception_code = Some(value.into());
        }
    }
    if status == 204 || status == 304 {
        head.rest = Rest::Bytes(0);
    }
    Ok(Some((head, length)))
}

pub struct Response {
    pub status: u16,
    pub exception_code: Option<String>,
    /// Whether the body is an lz4 frame.
    pub is_packed: bool,
    pub body: Body,
}

/// What is left to read of a body.
#[derive(Clone, Copy, PartialEq)]
enum Rest {
    Bytes(u64),
    /// Chunks, of which the next one starts here.
    Chunks,
    /// So much of a chunk, and more chunks after it.
    Chunk(u64),
    UntilClosed,
}

/// The body of an answer. The connection is free for the next statement once it is read to its end.
pub struct Body {
    client: Arc<Client>,
    /// None once everything is read.
    connection: Option<Connection>,
    rest: Rest,
    is_kept: bool,
    timeout: Duration,
}

impl Body {
    fn end(&mut self) {
        let connection = self.connection.take();
        if let Some(connection) = connection.filter(|_| self.is_kept) {
            self.client.keep(connection);
        }
    }
}

impl Read for Body {
    fn read(&mut self, out: &mut [u8]) -> io::Result<usize> {
        let Some(connection) = self.connection.as_mut().filter(|_| !out.is_empty()) else {
            return Ok(0);
        };
        let limit = |connection: &mut Connection| connection.limit(0, self.timeout);
        if self.rest == Rest::Chunks {
            let size = connection.parse(MAX_HEAD, limit, parse_chunk)?;
            self.rest = Rest::Chunk(size);
            if size == 0 {
                self.end();
                return Ok(0);
            }
        }
        let left = match self.rest {
            Rest::Bytes(0) => {
                self.end();
                return Ok(0);
            }
            Rest::Bytes(left) | Rest::Chunk(left) => left,
            Rest::UntilClosed | Rest::Chunks => u64::MAX,
        };
        if connection.start == connection.end {
            limit(connection)?;
        }
        let count = connection.read(out, left)?;
        if count == 0 {
            self.connection = None;
            return match self.rest {
                Rest::UntilClosed => Ok(0),
                _ => Err(cut_off()),
            };
        }
        let left = left - count as u64;
        self.rest = match self.rest {
            Rest::Bytes(_) => Rest::Bytes(left),
            Rest::Chunk(_) if left > 0 => Rest::Chunk(left),
            Rest::Chunk(_) => {
                connection.parse(2, limit, |bytes| match bytes {
                    [b'\r', b'\n', ..] => Ok(Some(((), 2))),
                    [] | [b'\r'] => Ok(None),
                    _ => Err(invalid("a chunk that is too long")),
                })?;
                Rest::Chunks
            }
            rest => rest,
        };
        if self.rest == Rest::Bytes(0) {
            self.end();
        }
        Ok(count)
    }
}

/// The size of the next chunk. The last one has none, and trailers that nobody asked for behind it.
fn parse_chunk(bytes: &[u8]) -> io::Result<Option<(u64, usize)>> {
    let (length, size) = match httparse::parse_chunk_size(bytes) {
        Ok(httparse::Status::Complete(chunk)) => chunk,
        Ok(httparse::Status::Partial) => return Ok(None),
        Err(_) => return Err(invalid("a chunk without a size")),
    };
    if size > 0 {
        return Ok(Some((size, length)));
    }
    let mut trailers = [httparse::EMPTY_HEADER; MAX_HEADERS];
    match httparse::parse_headers(&bytes[length..], &mut trailers) {
        Ok(httparse::Status::Complete((trailers, _))) => Ok(Some((0, length + trailers))),
        Ok(httparse::Status::Partial) => Ok(None),
        Err(error) => Err(invalid(&error.to_string())),
    }
}

#[cfg(test)]
mod tests {
    use std::{net::TcpListener, sync::mpsc, thread};

    use super::*;

    /// A server that gives each of its connections some answers, one for each request.
    fn server(connections: Vec<Vec<&'static str>>) -> (Arc<Client>, mpsc::Receiver<String>) {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let url = format!("http://{}/", listener.local_addr().unwrap());
        let (send, requests) = mpsc::channel();
        thread::spawn(move || {
            for answers in connections {
                let (mut stream, _) = listener.accept().unwrap();
                for answer in answers {
                    let mut request = vec![0; 4096];
                    let length = stream.read(&mut request).unwrap();
                    let request = String::from_utf8_lossy(&request[..length]).into_owned();
                    let _ = send.send(request);
                    // In two parts, as a network may deliver it.
                    let (first, second) = answer.split_at(answer.len() / 2);
                    stream.write_all(first.as_bytes()).unwrap();
                    thread::sleep(Duration::from_millis(5));
                    stream.write_all(second.as_bytes()).unwrap();
                }
            }
        });
        let client = Client::new(&url, "me", "secret", &[("session_timezone", "UTC")]).unwrap();
        (Arc::new(client), requests)
    }

    fn ask(client: &Arc<Client>, timeout: Duration) -> Result<(u16, io::Result<String>), Error> {
        let request = Request {
            params: &[("param_p1".into(), "a b&c".into())],
            settings: &[],
            is_packed: false,
            body: &[b"SELECT ", b"", b"1"],
            timeout,
        };
        let mut answer = client.send(&request)?;
        let mut text = String::new();
        let read = answer.body.read_to_string(&mut text);
        Ok((answer.status, read.map(|_| text)))
    }

    const SOON: Duration = Duration::from_secs(5);
    const WHOLE: &str = "HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nhello";
    const CHUNKS: &str = "HTTP/1.1 200 OK\r\nTransfer-Encoding: Chunked\r\n\r\n3\r\nhel\r\n2;x=y\r\nlo\r\n0\r\nTrailer: 1\r\n\r\n";

    #[test]
    fn a_connection_is_kept_for_the_next_statement() {
        let continued: &str = Box::leak(format!("HTTP/1.1 100 Continue\r\n\r\n{WHOLE}").into());
        let (client, requests) = server(vec![vec![WHOLE, CHUNKS, continued]]);
        for _ in 0..3 {
            let (status, text) = ask(&client, SOON).unwrap();
            assert_eq!((status, &*text.unwrap()), (200, "hello"));
            assert_eq!(client.idle.guard().len(), 1);
        }
        let request = requests.recv().unwrap();
        let (head, body) = request.split_once("\r\n\r\n").unwrap();
        assert!(
            head.starts_with("POST /?session_timezone=UTC&param_p1=a+b%26c HTTP/1.1\r\nhost: 127."),
            "{head}"
        );
        assert!(head.contains("\r\nauthorization: Basic bWU6c2VjcmV0\r\n"));
        assert!(head.ends_with("\r\ncontent-length: 8"));
        assert_eq!(body, "SELECT 1");
    }

    #[test]
    fn a_closed_connection_is_replaced() {
        const LAST: &str = "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: 0\r\n\r\n";
        let (client, _requests) = server(vec![vec![WHOLE], vec![LAST], vec![WHOLE]]);
        ask(&client, SOON).unwrap().1.unwrap();
        thread::sleep(Duration::from_millis(50));
        assert_eq!(ask(&client, SOON).unwrap().1.unwrap(), "");
        assert!(client.idle.guard().is_empty());
        assert_eq!(ask(&client, SOON).unwrap().1.unwrap(), "hello");
    }

    #[test]
    fn an_answer_that_ends_early_is_an_error() {
        for cut in [
            "HTTP/1.1 200 OK\r\nContent-Length: 9\r\n\r\nhello",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n",
            "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n9\r\nhello",
        ] {
            let (client, _requests) = server(vec![vec![cut]]);
            let read = ask(&client, SOON).unwrap().1;
            assert_eq!(read.unwrap_err().kind(), ErrorKind::ConnectionAborted);
            assert!(client.idle.guard().is_empty());
        }
        let (client, _requests) = server(vec![vec!["HTTP/1.1 200 OK\r\n"]]);
        assert!(!ask(&client, SOON).unwrap_err().is_refused);
        let (client, _requests) = server(vec![vec!["HTTP/1.0 200 OK\r\n\r\nhello"]]);
        assert_eq!(ask(&client, SOON).unwrap().1.unwrap(), "hello");
    }

    #[test]
    fn a_server_that_says_nothing_is_given_up_on() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let url = format!("http://{}", listener.local_addr().unwrap());
        let client = Arc::new(Client::new(&url, "", "", &[]).unwrap());
        let begun = Instant::now();
        let error = ask(&client, Duration::from_millis(100)).unwrap_err();
        assert_eq!(error.to_string(), "no answer: timed out");
        assert!(!error.is_refused);
        assert!(begun.elapsed() < Duration::from_secs(2));
        drop(listener);
        assert!(ask(&client, SOON).unwrap_err().is_refused);
    }
}
