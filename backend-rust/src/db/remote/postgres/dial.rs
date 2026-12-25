//! Connecting to the server.

use std::{
    sync::Mutex,
    time::{Duration, Instant},
};

use rusqlite::Result;

use super::{Role, unavailable};
use crate::db::remote::setting;
use crate::unwind::Lock;

/// A server that refuses costs nobody any time, unlike one that cannot be reached.
const REFUSED: Duration = Duration::from_millis(500);
const RETRY_AFTER: Duration = Duration::from_secs(1);

/// Runs `dial` unless the server was unreachable a moment ago: one caller a second then tries it and the
/// others fail at once, instead of each waiting out the connect timeout. A server that refuses is asked by
/// everyone, so the first request after a restart finds it back.
pub fn reach<T>(dial: impl FnOnce() -> Result<T>) -> Result<T> {
    static DOWN: Mutex<Option<Instant>> = Mutex::new(None);
    if let Some(since) = DOWN.guard().as_mut() {
        if since.elapsed() < RETRY_AFTER {
            return Err(unavailable("the last attempt to connect failed"));
        }
        *since = Instant::now();
    }
    let started = Instant::now();
    let result = dial();
    let is_down = result.is_err() && started.elapsed() > REFUSED;
    *DOWN.guard() = is_down.then(Instant::now);
    result
}

pub fn session(role: Role) -> Result<libpq::Connection> {
    let sslmode = setting("POSTGRES_SSLMODE", "disable");
    let certificates = sslmode
        .starts_with("verify-")
        .then(system_certificates)
        .flatten();
    let mut options = vec![
        ("host", setting("POSTGRES_HOST", "localhost")),
        ("port", setting("POSTGRES_PORT", "5432")),
        ("user", setting("POSTGRES_USERNAME", "traceway")),
        ("password", setting("POSTGRES_PASSWORD", "")),
        ("dbname", setting("POSTGRES_DATABASE", "traceway")),
        ("sslmode", sslmode),
        ("application_name", "traceway".into()),
        (
            "connect_timeout",
            if role == Role::Lookup { "2" } else { "10" }.into(),
        ),
        // A server that vanished without closing the connection must not hold a session for the
        // kernel's quarter of an hour.
        ("keepalives_idle", "30".into()),
        ("keepalives_interval", "10".into()),
        ("keepalives_count", "3".into()),
        ("tcp_user_timeout", "60000".into()),
    ];
    options.extend(certificates.map(|file| ("sslrootcert", file)));
    let options = options
        .iter()
        .map(|(name, value)| (*name, value.as_str()))
        .collect();
    libpq::Connection::with_params(&options, false).map_err(unavailable)
}

/// The certificates of the system. Without a file libpq looks for one in the home directory, and refuses
/// to connect when there is none.
fn system_certificates() -> Option<String> {
    if !setting("PGSSLROOTCERT", "").is_empty() {
        return None;
    }
    let file = openssl_probe::probe().cert_file?;
    file.into_os_string().into_string().ok()
}
