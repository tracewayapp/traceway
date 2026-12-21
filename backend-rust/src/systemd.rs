use std::{
    env,
    os::unix::net::{SocketAddr, UnixDatagram},
    sync::mpsc,
    thread,
    time::{Duration, Instant},
};

const HEARTBEAT: Duration = Duration::from_secs(10);
const EXTENSION: Duration = Duration::from_secs(60);
const BUDGET: Duration = Duration::from_secs(30 * 60);

// Like sd_notify: Ok(false) when NOTIFY_SOCKET is unset. A full socket must not
// hold up startup, so every send gives up after 250ms.
fn notify(state: &str) -> std::io::Result<bool> {
    let Some(socket) = env::var("NOTIFY_SOCKET").ok().filter(|s| !s.is_empty()) else {
        return Ok(false);
    };
    let addr = if let Some(name) = socket.strip_prefix('@') {
        use std::os::linux::net::SocketAddrExt;
        SocketAddr::from_abstract_name(name.as_bytes())?
    } else {
        SocketAddr::from_pathname(&socket)?
    };
    let conn = UnixDatagram::unbound()?;
    conn.set_write_timeout(Some(Duration::from_millis(250)))?;
    conn.connect_addr(&addr)?;
    conn.send(state.as_bytes())?;
    Ok(true)
}

fn report(what: &str, e: impl std::fmt::Display) {
    crate::monitoring::log(&format!("Systemd notification failed: {what}: {e}"))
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

// Keeps extending the unit's startup timeout while migrations run, within a
// budget, so a stalled migration still falls back to the unit's own timeout.
pub fn migrations() -> Heartbeat {
    if !env::var("NOTIFY_SOCKET").is_ok_and(|s| !s.is_empty()) {
        return Heartbeat(None);
    }
    let (stop, stopped) = mpsc::channel::<()>();
    let deadline = Instant::now() + BUDGET;
    let done = thread::spawn(move || {
        let mut failed = false;
        loop {
            let remaining = deadline.saturating_duration_since(Instant::now());
            if remaining < Duration::from_micros(1) {
                return;
            }
            let result = notify(&extend_message(remaining.min(EXTENSION)));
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
    Heartbeat(Some((stop, done)))
}

fn extend_message(window: Duration) -> String {
    format!("EXTEND_TIMEOUT_USEC={}", window.as_micros())
}

fn watchdog_interval() -> Option<Duration> {
    let usec = env::var("WATCHDOG_USEC").ok()?.parse::<u64>().ok()?;
    if let Ok(pid) = env::var("WATCHDOG_PID")
        && pid.parse::<u32>().ok() != Some(std::process::id())
    {
        return None;
    }
    (usec > 0).then(|| (Duration::from_micros(usec) / 2).min(Duration::from_secs(5)))
}

pub fn ready() {
    match notify("READY=1") {
        Ok(true) => crate::monitoring::log("Notified systemd that service is ready"),
        Ok(false) => {}
        Err(e) => report("notify systemd that service is ready", e),
    }
    let Some(interval) = watchdog_interval() else {
        return;
    };
    crate::monitoring::log(&format!(
        "Systemd watchdog heartbeat interval: {}",
        crate::monitoring::go_millis(interval)
    ));
    thread::spawn(move || {
        let mut failed = false;
        loop {
            thread::sleep(interval);
            match crate::unwind::tick(|| notify("WATCHDOG=1")).unwrap_or(Ok(false)) {
                Ok(true) => {
                    if failed {
                        crate::monitoring::log("Systemd watchdog heartbeat delivery recovered");
                    }
                    failed = false
                }
                result => {
                    if !failed {
                        match result {
                            Err(e) => report("send systemd watchdog heartbeat", e),
                            _ => {
                                report("send systemd watchdog heartbeat", "NOTIFY_SOCKET is unset")
                            }
                        }
                    }
                    failed = true
                }
            }
        }
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn extension_messages_and_watchdog_interval_match_go() {
        assert_eq!(
            extend_message(Duration::from_secs(60)),
            "EXTEND_TIMEOUT_USEC=60000000"
        );
        unsafe {
            env::remove_var("WATCHDOG_PID");
            env::set_var("WATCHDOG_USEC", "4000000");
        }
        assert_eq!(watchdog_interval(), Some(Duration::from_secs(2)));
        unsafe { env::set_var("WATCHDOG_USEC", "60000000") };
        assert_eq!(watchdog_interval(), Some(Duration::from_secs(5)));
        unsafe { env::set_var("WATCHDOG_PID", "1") };
        assert_eq!(watchdog_interval(), None);
        unsafe {
            env::remove_var("WATCHDOG_PID");
            env::remove_var("WATCHDOG_USEC");
        }
        assert_eq!(watchdog_interval(), None);
    }

    #[test]
    fn notifications_reach_the_socket() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("notify");
        let server = UnixDatagram::bind(&path).unwrap();
        unsafe { env::set_var("NOTIFY_SOCKET", &path) };
        assert!(notify("READY=1").unwrap());
        let mut buf = [0; 64];
        let n = server.recv(&mut buf).unwrap();
        assert_eq!(&buf[..n], b"READY=1");
        let heartbeat = migrations();
        let n = server.recv(&mut buf).unwrap();
        assert!(
            std::str::from_utf8(&buf[..n])
                .unwrap()
                .starts_with("EXTEND_TIMEOUT_USEC=60000000")
        );
        drop(heartbeat);
        unsafe { env::remove_var("NOTIFY_SOCKET") };
        assert!(!notify("READY=1").unwrap());
    }
}
