//! A tunnel through an HTTP proxy, which the HTTP client reaches at a local port.

use std::{
    borrow::Cow,
    error::Error,
    io::{self, ErrorKind, Read, Write},
    net::{TcpListener, TcpStream, ToSocketAddrs},
    thread,
    time::{Duration, Instant},
};

use base64::{Engine, engine::general_purpose::STANDARD};
use openssl::ssl::{SslConnector, SslMethod, SslStream, SslVerifyMode};
use percent_encoding::percent_decode_str;
use url::Url;

const MAX_HEAD: usize = 64 << 10;

pub struct Route<'a> {
    pub proxy: &'a Url,
    /// The host and port the proxy connects to.
    pub target: String,
    /// The probe's own Proxy-Authorization, for a proxy whose address has no credentials.
    pub authorization: Option<&'a str>,
    pub skip_tls_verify: bool,
    pub deadline: Instant,
}

pub fn address(url: &Url) -> String {
    let host = url.host_str().unwrap_or_default();
    format!("{host}:{}", url.port_or_known_default().unwrap_or_default())
}

impl Route<'_> {
    /// Opens the tunnel and returns the local port that leads into it.
    pub fn open(&self) -> Result<u16, String> {
        let scheme = self.proxy.scheme();
        if !matches!(scheme, "http" | "https") {
            return Err(format!(
                "unsupported proxy scheme {scheme:?} for a custom Host header"
            ));
        }
        let mut stream = self
            .dial()
            .map_err(|error| format!("dial proxy: {error}"))?;
        stream
            .write_all(self.connect_request().as_bytes())
            .and_then(|()| stream.flush())
            .map_err(|error| format!("send proxy CONNECT: {error}"))?;
        let status = read_status(&mut stream)
            .map_err(|error| format!("read proxy CONNECT response: {error}"))?;
        if status != 200 {
            let target = &self.target;
            return Err(format!(
                "proxy rejected CONNECT to {target} for the custom Host header (HTTP {status})"
            ));
        }
        relay(stream, self.deadline).map_err(|error| error.to_string())
    }

    fn left(&self) -> Duration {
        let left = self.deadline.saturating_duration_since(Instant::now());
        left.max(Duration::from_millis(1))
    }

    fn dial(&self) -> Result<Stream, Box<dyn Error>> {
        let proxy = address(self.proxy);
        let mut failure = format!("dial tcp {proxy}: no addresses");
        for candidate in proxy.to_socket_addrs()? {
            let socket = match TcpStream::connect_timeout(&candidate, self.left()) {
                Ok(socket) => socket,
                Err(error) => {
                    failure = match error.kind() {
                        ErrorKind::ConnectionRefused => {
                            format!("dial tcp {proxy}: connect: connection refused")
                        }
                        _ => format!("dial tcp {proxy}: {error}"),
                    };
                    continue;
                }
            };
            socket.set_read_timeout(Some(self.left()))?;
            socket.set_write_timeout(Some(self.left()))?;
            return if self.proxy.scheme() == "https" {
                self.encrypt(socket)
            } else {
                Ok(Stream::Plain(socket))
            };
        }
        Err(failure.into())
    }

    fn encrypt(&self, socket: TcpStream) -> Result<Stream, Box<dyn Error>> {
        let mut connector = SslConnector::builder(SslMethod::tls_client())?;
        connector.set_alpn_protos(b"\x08http/1.1")?;
        if self.skip_tls_verify {
            connector.set_verify(SslVerifyMode::NONE);
        }
        let name = self.proxy.host_str().unwrap_or_default();
        let stream = connector
            .build()
            .configure()?
            .verify_hostname(!self.skip_tls_verify)
            .connect(name.trim_matches(['[', ']']), socket)?;
        Ok(Stream::Tls(Box::new(stream)))
    }

    fn connect_request(&self) -> String {
        let target = &self.target;
        let mut request = format!(
            "CONNECT {target} HTTP/1.1\r\nHost: {target}\r\nUser-Agent: Traceway-Synthetics/1.0\r\n"
        );
        if let Some(authorization) = self.credentials() {
            request += &format!("Proxy-Authorization: {authorization}\r\n");
        }
        request + "\r\n"
    }

    fn credentials(&self) -> Option<Cow<'_, str>> {
        let (user, password) = (self.proxy.username(), self.proxy.password());
        if user.is_empty() && password.is_none() {
            return self.authorization.map(Cow::from);
        }
        let mut credentials = percent_decode_str(user).collect::<Vec<u8>>();
        credentials.push(b':');
        credentials.extend(percent_decode_str(password.unwrap_or_default()));
        Some(format!("Basic {}", STANDARD.encode(credentials)).into())
    }
}

/// Reads the head of the proxy's answer and not a byte more, which would belong to the site behind it.
fn read_status(stream: &mut Stream) -> Result<u16, String> {
    let mut head = Vec::new();
    let mut byte = [0];
    while !head.ends_with(b"\r\n\r\n") {
        let read = stream.read(&mut byte).map_err(|error| error.to_string())?;
        if read == 0 || head.len() >= MAX_HEAD {
            return Err(if head.is_empty() {
                "EOF"
            } else {
                "unexpected EOF"
            }
            .into());
        }
        head.push(byte[0]);
    }
    let head = String::from_utf8_lossy(&head);
    let line = head.lines().next().unwrap_or_default();
    let mut words = line.split(' ');
    let is_http = words.next().is_some_and(|word| word.starts_with("HTTP/"));
    let status = words.next().filter(|status| is_http && status.len() == 3);
    status
        .and_then(|status| status.parse().ok())
        .ok_or_else(|| format!("malformed HTTP response {line:?}"))
}

enum Stream {
    Plain(TcpStream),
    Tls(Box<SslStream<TcpStream>>),
}

impl Stream {
    fn socket(&self) -> &TcpStream {
        match self {
            Self::Plain(socket) => socket,
            Self::Tls(stream) => stream.get_ref(),
        }
    }
}

impl Read for Stream {
    fn read(&mut self, buffer: &mut [u8]) -> io::Result<usize> {
        match self {
            Self::Plain(socket) => socket.read(buffer),
            Self::Tls(stream) => stream.read(buffer),
        }
    }
}

impl Write for Stream {
    fn write(&mut self, buffer: &[u8]) -> io::Result<usize> {
        match self {
            Self::Plain(socket) => socket.write(buffer),
            Self::Tls(stream) => stream.write(buffer),
        }
    }

    fn flush(&mut self) -> io::Result<()> {
        match self {
            Self::Plain(socket) => socket.flush(),
            Self::Tls(stream) => stream.flush(),
        }
    }
}

/// Copies between the tunnel and the first connection to a local port, until `deadline`.
fn relay(tunnel: Stream, deadline: Instant) -> io::Result<u16> {
    let listener = TcpListener::bind("127.0.0.1:0")?;
    let port = listener.local_addr()?.port();
    listener.set_nonblocking(true)?;
    // Whatever goes wrong here ends both connections, and the HTTP client reports it.
    thread::spawn(move || {
        let client = until(deadline, || listener.accept())?.0;
        client.set_nonblocking(true)?;
        tunnel.socket().set_nonblocking(true)?;
        copy(client, tunnel, deadline)
    });
    Ok(port)
}

/// Tries again as long as there is nothing to do.
fn until<T>(deadline: Instant, mut attempt: impl FnMut() -> io::Result<T>) -> io::Result<T> {
    loop {
        match attempt() {
            Err(error) if error.kind() == ErrorKind::WouldBlock && Instant::now() < deadline => {
                thread::sleep(Duration::from_millis(1));
            }
            result => return result,
        }
    }
}

/// One thread serves both directions, because a TLS stream cannot be split.
fn copy(mut client: TcpStream, mut tunnel: Stream, deadline: Instant) -> io::Result<()> {
    let mut buffer = [0; 16 << 10];
    loop {
        until(deadline, || {
            let up = forward(&mut client, &mut tunnel, &mut buffer, deadline)?;
            let down = forward(&mut tunnel, &mut client, &mut buffer, deadline)?;
            if up || down {
                Ok(())
            } else {
                Err(ErrorKind::WouldBlock.into())
            }
        })?;
    }
}

/// Returns whether there was anything to copy.
fn forward(
    from: &mut impl Read,
    to: &mut impl Write,
    buffer: &mut [u8],
    deadline: Instant,
) -> io::Result<bool> {
    let read = match from.read(buffer) {
        Ok(0) => return Err(ErrorKind::UnexpectedEof.into()),
        Ok(read) => read,
        Err(error) if error.kind() == ErrorKind::WouldBlock => return Ok(false),
        Err(error) => return Err(error),
    };
    let mut rest = &buffer[..read];
    while !rest.is_empty() {
        match until(deadline, || to.write(rest))? {
            0 => return Err(ErrorKind::WriteZero.into()),
            written => rest = &rest[written..],
        }
    }
    until(deadline, || to.flush())?;
    Ok(true)
}
