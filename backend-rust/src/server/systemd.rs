//! Tells systemd how the server is doing: starting, ready, and alive.
use crate::monitoring;
use std::{
    env, io,
    os::unix::net::{SocketAddr, UnixDatagram},
    process,
    sync::mpsc,
    thread,
    time::{Duration, Instant},
};

const HEARTBEAT: Duration = Duration::from_secs(10);
const EXTENSION: Duration = Duration::from_secs(60);
const BUDGET: Duration = Duration::from_secs(30 * 60);

/// Where systemd listens, if it started the server and wants to know.
fn socket() -> Option<String> {
    env::var("NOTIFY_SOCKET").ok().filter(|s| !s.is_empty())
}

/// A full socket must not hold up startup, so a send gives up after 250 ms.
fn notify(socket: &str, state: &str) -> io::Result<()> {
    let addr = if let Some(name) = socket.strip_prefix('@') {
        use std::os::linux::net::SocketAddrExt;
        SocketAddr::from_abstract_name(name.as_bytes())?
    } else {
        SocketAddr::from_pathname(socket)?
    };
    let conn = UnixDatagram::unbound()?;
    conn.set_write_timeout(Some(Duration::from_millis(250)))?;
    conn.connect_addr(&addr)?;
    conn.send(state.as_bytes())?;
    Ok(())
}

fn report(what: &str, e: impl std::fmt::Display) {
    monitoring::log(&format!("Systemd notification failed: {what}: {e}"))
}

pub struct Heartbeat(Option<(mpsc::Sender<()>, thread::JoinHandle<()>)>);

impl Drop for Heartbeat {
    fn drop(&mut self) {
        if let Some((stop, done)) = self.0.take() {
            drop(stop);
            let _ = done.join();
        }
    }
}

/// Keeps extending the unit's startup timeout while migrations run, within a budget, so a stalled
/// migration still falls back to the unit's own timeout.
pub fn migrations() -> Heartbeat {
    Heartbeat(socket().map(extend))
}

fn extend(socket: String) -> (mpsc::Sender<()>, thread::JoinHandle<()>) {
    let (stop, stopped) = mpsc::channel::<()>();
    let deadline = Instant::now() + BUDGET;
    let done = thread::spawn(move || {
        let mut failed = false;
        loop {
            let remaining = deadline.saturating_duration_since(Instant::now());
            if remaining < Duration::from_micros(1) {
                return;
            }
            let result = notify(&socket, &extend_message(remaining.min(EXTENSION)));
            if let Err(e) = &result
                && !failed
            {
                report("extend systemd migration timeout", e);
            }
            failed = result.is_err();
            if !matches!(
                stopped.recv_timeout(HEARTBEAT),
                Err(mpsc::RecvTimeoutError::Timeout)
            ) {
                return;
            }
        }
    });
    (stop, done)
}

fn extend_message(window: Duration) -> String {
    format!("EXTEND_TIMEOUT_USEC={}", window.as_micros())
}

/// How often to tell the watchdog that the server is alive. `pid` is the process it watches.
fn watchdog_interval(usec: Option<String>, pid: Option<String>) -> Option<Duration> {
    let usec = usec?.parse::<u64>().ok()?;
    if pid.is_some_and(|pid| pid.parse() != Ok(process::id())) {
        return None;
    }
    (usec > 0).then(|| (Duration::from_micros(usec) / 2).min(Duration::from_secs(5)))
}

pub fn ready() {
    let socket = socket();
    match socket.as_deref().map(|socket| notify(socket, "READY=1")) {
        Some(Ok(())) => monitoring::log("Notified systemd that service is ready"),
        Some(Err(e)) => report("notify systemd that service is ready", e),
        None => {}
    }
    let watchdog = watchdog_interval(
        env::var("WATCHDOG_USEC").ok(),
        env::var("WATCHDOG_PID").ok(),
    );
    if let Some(interval) = watchdog {
        monitoring::log(&format!(
            "Systemd watchdog heartbeat interval: {interval:?}"
        ));
        thread::spawn(move || beat(socket.as_deref(), interval));
    }
}

fn beat(socket: Option<&str>, interval: Duration) {
    let mut failed = false;
    loop {
        thread::sleep(interval);
        let error = match socket.map(|socket| notify(socket, "WATCHDOG=1")) {
            Some(Ok(())) => None,
            Some(Err(error)) => Some(error.to_string()),
            None => Some("NOTIFY_SOCKET is unset".to_owned()),
        };
        match &error {
            Some(error) if !failed => report("send systemd watchdog heartbeat", error),
            None if failed => monitoring::log("Systemd watchdog heartbeat delivery recovered"),
            _ => {}
        }
        failed = error.is_some();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_watchdog_beats_twice_per_interval() {
        assert_eq!(
            extend_message(Duration::from_secs(60)),
            "EXTEND_TIMEOUT_USEC=60000000"
        );
        let every = |usec: &str, pid| watchdog_interval(Some(usec.into()), pid);
        assert_eq!(every("4000000", None), Some(Duration::from_secs(2)));
        assert_eq!(every("60000000", None), Some(Duration::from_secs(5)));
        let own = process::id().to_string();
        assert_eq!(every("4000000", Some(own)), Some(Duration::from_secs(2)));
        assert_eq!(every("4000000", Some("1".into())), None);
        assert_eq!(every("0", None), None);
        assert_eq!(watchdog_interval(None, None), None);
    }

    #[test]
    fn notifications_reach_the_socket() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("notify");
        let server = UnixDatagram::bind(&path).unwrap();
        let socket = path.to_str().unwrap();
        notify(socket, "READY=1").unwrap();
        let mut buf = [0; 64];
        let n = server.recv(&mut buf).unwrap();
        assert_eq!(&buf[..n], b"READY=1");
        let heartbeat = Heartbeat(Some(extend(socket.into())));
        let n = server.recv(&mut buf).unwrap();
        assert!(
            std::str::from_utf8(&buf[..n])
                .unwrap()
                .starts_with("EXTEND_TIMEOUT_USEC=60000000")
        );
        drop(heartbeat);
    }
}
