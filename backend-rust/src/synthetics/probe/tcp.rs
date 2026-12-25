//! The TCP probe.

use std::{
    io::{self, Read, Write},
    net::{SocketAddr, TcpStream, ToSocketAddrs},
    time::{Duration, Instant},
};

use openssl::ssl::{SslConnector, SslMethod};
use serde::Deserialize;

use super::Measurement;
use crate::{
    error::{Result, validation},
    synthetics::{failure, network},
};

/// How much of an answer is searched for the expected text.
const MAX_ANSWER: usize = 64 << 10;

#[derive(Default, Deserialize, PartialEq)]
#[serde(default, rename_all = "camelCase")]
pub struct Tcp {
    host: String,
    port: i64,
    use_tls: bool,
    send_payload: String,
    expect_contains: String,
    tls_min_days_remaining: i64,
}

impl Tcp {
    pub fn validate(&self) -> Result<()> {
        if self.host.trim().is_empty() {
            return Err(validation("Host is required."));
        }
        if !(1..=65535).contains(&self.port) {
            return Err(validation("Port must be between 1 and 65535."));
        }
        Ok(())
    }

    pub fn run(&self, timeout: Duration, measured: &mut Measurement) -> Result<(), String> {
        let start = Instant::now();
        let result = self.converse(start + timeout, measured);
        measured.latency_ms = super::http::millis(start);
        result?;
        let missing = "the check does not use TLS";
        match measured.expiry(self.tls_min_days_remaining, missing) {
            Some(expiry) => Err(expiry),
            None => Ok(()),
        }
    }

    fn converse(&self, deadline: Instant, measured: &mut Measurement) -> Result<(), String> {
        let host = self.host.trim();
        let socket = Timed {
            socket: self.connect(deadline)?,
            deadline,
        };
        if !self.use_tls {
            return self.exchange(socket);
        }
        let stream = SslConnector::builder(SslMethod::tls_client())
            .map_err(|error| error.to_string())?
            .build()
            .connect(host, socket)
            .map_err(|error| format!("TLS handshake failed: {error}"))?;
        if let Some(certificate) = stream.ssl().peer_certificate() {
            measured.certificate(&certificate);
        }
        self.exchange(stream)
    }

    /// Connects to the first address that answers, or fails like the first one.
    fn connect(&self, deadline: Instant) -> Result<TcpStream, String> {
        let host = self.host.trim();
        let port = u16::try_from(self.port).map_err(|_| "invalid port")?;
        let addresses: Vec<SocketAddr> = (host, port)
            .to_socket_addrs()
            .map_err(|_| format!("dial tcp: lookup {host}: no such host"))?
            .collect();
        if network::restricted() && addresses.iter().any(|addr| network::private(addr.ip())) {
            return Err(format!(
                "destination {host:?} resolves to a private address"
            ));
        }
        let mut failure = None;
        for address in addresses {
            let left = deadline.saturating_duration_since(Instant::now());
            match TcpStream::connect_timeout(&address, left) {
                Ok(socket) => return Ok(socket),
                Err(error) => {
                    failure.get_or_insert_with(|| failure::dial(&address, &error));
                }
            }
        }
        Err(failure.unwrap_or_else(|| "connection failed".into()))
    }

    /// Sends the payload and waits for the expected text.
    fn exchange(&self, mut socket: impl Read + Write) -> Result<(), String> {
        socket
            .write_all(self.send_payload.as_bytes())
            .map_err(|error| format!("write failed: {error}"))?;
        let expected = &self.expect_contains;
        if expected.is_empty() {
            return Ok(());
        }
        let mut received = Vec::new();
        let mut buffer = [0; 4096];
        while received.len() < MAX_ANSWER {
            match socket.read(&mut buffer) {
                Ok(0) | Err(_) => break,
                Ok(read) => received.extend_from_slice(&buffer[..read]),
            }
            if String::from_utf8_lossy(&received).contains(expected) {
                return Ok(());
            }
        }
        received.truncate(200);
        let preview = String::from_utf8_lossy(&received);
        Err(format!(
            "response does not contain {expected:?} (got {preview:?})"
        ))
    }
}

/// A socket with one deadline for everything, however slowly the other side answers.
#[derive(Debug)]
struct Timed {
    socket: TcpStream,
    deadline: Instant,
}

impl Timed {
    fn left(&self) -> io::Result<Duration> {
        let left = self.deadline.saturating_duration_since(Instant::now());
        if left.is_zero() {
            return Err(io::Error::new(io::ErrorKind::TimedOut, "i/o timeout"));
        }
        Ok(left)
    }
}

impl Read for Timed {
    fn read(&mut self, buffer: &mut [u8]) -> io::Result<usize> {
        self.socket.set_read_timeout(Some(self.left()?))?;
        self.socket.read(buffer)
    }
}

impl Write for Timed {
    fn write(&mut self, buffer: &[u8]) -> io::Result<usize> {
        self.socket.set_write_timeout(Some(self.left()?))?;
        self.socket.write(buffer)
    }

    fn flush(&mut self) -> io::Result<()> {
        self.socket.flush()
    }
}
