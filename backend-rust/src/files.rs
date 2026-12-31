//! How many files and connections this process may have open.

use std::{io, sync::OnceLock};

/// What the process was started with.
static STARTED_WITH: OnceLock<libc::rlimit> = OnceLock::new();

/// Raises the limit as far as the host allows. The usual 1,024 are there for programs that call `select`;
/// every client takes a file here, and with none left no database can be reached.
pub fn raise_limit() -> io::Result<()> {
    let limit = limit()?;
    STARTED_WITH.get_or_init(|| limit);
    set_limit(&libc::rlimit {
        rlim_cur: limit.rlim_max,
        ..limit
    })
}

/// Gives a process that is about to become another program the limit this one was started with. Makes
/// only system calls, as it has to between a fork and what follows it.
pub fn restore_limit() -> io::Result<()> {
    STARTED_WITH.get().map_or(Ok(()), set_limit)
}

#[expect(unsafe_code)]
fn limit() -> io::Result<libc::rlimit> {
    let mut limit = libc::rlimit {
        rlim_cur: 0,
        rlim_max: 0,
    };
    // SAFETY: `limit` is a valid place for the answer.
    match unsafe { libc::getrlimit(libc::RLIMIT_NOFILE, &raw mut limit) } {
        0 => Ok(limit),
        _ => Err(io::Error::last_os_error()),
    }
}

#[expect(unsafe_code)]
fn set_limit(limit: &libc::rlimit) -> io::Result<()> {
    // SAFETY: `limit` is a valid limit to read.
    match unsafe { libc::setrlimit(libc::RLIMIT_NOFILE, limit) } {
        0 => Ok(()),
        _ => Err(io::Error::last_os_error()),
    }
}

#[cfg(test)]
mod tests {
    use std::{os::unix::process::CommandExt, process::Command};

    use super::*;

    #[test]
    #[expect(unsafe_code)]
    fn only_this_process_has_the_higher_limit() {
        let all = limit().unwrap();
        let low = libc::rlimit {
            rlim_cur: all.rlim_max.min(1000),
            ..all
        };
        set_limit(&low).unwrap();
        raise_limit().unwrap();
        assert_eq!(limit().unwrap().rlim_cur, all.rlim_max);

        let mut child = Command::new("sh");
        child.args(["-c", "ulimit -Sn"]);
        // SAFETY: `restore_limit` makes only system calls.
        unsafe { child.pre_exec(restore_limit) };
        let limit = String::from_utf8(child.output().unwrap().stdout).unwrap();
        assert_eq!(limit.trim(), low.rlim_cur.to_string());
    }
}
