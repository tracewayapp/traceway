//! Keeps a check script away from the files and processes of its host.

use std::{
    env, fs, io,
    io::Read,
    mem,
    os::{
        fd::AsRawFd,
        unix::{fs::OpenOptionsExt, process::CommandExt},
    },
    path::{Path, PathBuf},
    process::{Command, Stdio},
    ptr,
};

use anyhow::{Context, Result, ensure};

/// What a browser needs of the system, each where it exists.
const SYSTEM: [&str; 19] = [
    "/usr",
    "/bin",
    "/lib",
    "/sbin",
    "/lib32",
    "/lib64",
    "/sys",
    "/etc/resolv.conf",
    "/etc/hosts",
    "/etc/nsswitch.conf",
    "/etc/ssl",
    "/etc/pki",
    "/etc/ca-certificates",
    "/etc/fonts",
    "/etc/passwd",
    "/etc/group",
    "/etc/machine-id",
    "/etc/localtime",
    "/etc/ld.so.cache",
];

pub struct Sandbox {
    harness: PathBuf,
    /// Where each run has a directory of its own.
    runs: PathBuf,
    node: PathBuf,
    browsers: PathBuf,
    /// Whether bubblewrap confines the scripts.
    isolated: bool,
}

impl Sandbox {
    /// `SYNTHETICS_BROWSER_SANDBOX` asks for bubblewrap (`bwrap`), for none (`off`), or for it where
    /// it works (`auto`, the default).
    pub fn detect(harness: &Path, runs: &Path) -> Result<Self> {
        let mode = env::var("SYNTHETICS_BROWSER_SANDBOX").unwrap_or_default();
        let mode = mode.trim().to_lowercase();
        ensure!(
            matches!(mode.as_str(), "" | "auto" | "off" | "bwrap"),
            "invalid browser sandbox"
        );
        let mut sandbox = Self {
            harness: harness.to_owned(),
            runs: runs.to_owned(),
            node: node()?,
            browsers: browsers(),
            isolated: mode != "off",
        };
        if sandbox.isolated && !sandbox.works()? {
            ensure!(mode != "bwrap", "browser sandbox probe failed");
            sandbox.isolated = false;
        }
        if !sandbox.isolated {
            eprintln!("WARNING: browser checks run without filesystem or process isolation");
        }
        Ok(sandbox)
    }

    fn works(&self) -> Result<bool> {
        let probe = tempfile::tempdir_in(&self.runs)?;
        let version = self.command(probe.path()).arg("--version").output();
        Ok(version.is_ok_and(|output| output.status.success()))
    }

    /// Node, to be run in `directory` and in a process group of its own, with an environment that
    /// tells nothing of this process.
    #[expect(unsafe_code)]
    pub fn command(&self, directory: &Path) -> Command {
        let mut command = if self.isolated {
            self.confined(directory)
        } else {
            Command::new(&self.node)
        };
        // A runner that reports to self-monitoring waits for SIGTERM on a thread of its own; the
        // check script must not inherit that mask.
        // SAFETY: sigemptyset and sigprocmask are async-signal-safe.
        unsafe {
            command.pre_exec(|| {
                let mut set: libc::sigset_t = mem::zeroed();
                libc::sigemptyset(&mut set);
                match libc::sigprocmask(libc::SIG_SETMASK, &set, ptr::null_mut()) {
                    0 => Ok(()),
                    _ => Err(io::Error::last_os_error()),
                }
            });
        }
        command
            .process_group(0)
            .env_clear()
            .env("PATH", env::var_os("PATH").unwrap_or_default())
            .env("HOME", directory.join("home"))
            .env("TMPDIR", directory)
            .env("PLAYWRIGHT_BROWSERS_PATH", &self.browsers)
            .env("PLAYWRIGHT_JSON_OUTPUT_NAME", directory.join("report.json"))
            .current_dir(directory)
            .stdin(Stdio::null());
        command
    }

    /// Node under bubblewrap, which sees the system read-only and of the runs only its own.
    fn confined(&self, directory: &Path) -> Command {
        let mut command = Command::new("bwrap");
        command
            .args(["--die-with-parent", "--new-session"])
            .args(["--unshare-user", "--unshare-pid", "--unshare-ipc"])
            .args(["--unshare-uts", "--unshare-cgroup-try"])
            .args(["--proc", "/proc", "--dev", "/dev"])
            .args(["--tmpfs", "/tmp", "--tmpfs", "/dev/shm"]);
        for path in SYSTEM {
            command.args(["--ro-bind-try", path, path]);
        }
        let installed = [
            self.node.parent().unwrap_or(&self.node),
            &self.browsers,
            &self.harness,
        ];
        for path in installed {
            if path.is_absolute() && path != Path::new("/") {
                command.arg("--ro-bind-try").arg(path).arg(path);
            }
        }
        command
            .arg("--tmpfs")
            .arg(&self.runs)
            .arg("--bind")
            .arg(directory)
            .arg(directory)
            .arg("--chdir")
            .arg(directory)
            .arg(&self.node);
        command
    }
}

fn node() -> Result<PathBuf> {
    let path = env::var_os("PATH").unwrap_or_default();
    let node = env::split_paths(&path)
        .map(|directory| directory.join("node"))
        .find(|node| node.is_file())
        .context("node not on PATH")?;
    Ok(node.canonicalize()?)
}

fn browsers() -> PathBuf {
    env::var_os("PLAYWRIGHT_BROWSERS_PATH").map_or_else(
        || PathBuf::from(env::var_os("HOME").unwrap_or_default()).join(".cache/ms-playwright"),
        PathBuf::from,
    )
}

/// A file a script left in `directory`: no link out of it, no device and no more than `limit`.
pub fn read(directory: &Path, path: &Path, limit: usize) -> Result<Vec<u8>> {
    let file = fs::OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(path)?;
    let metadata = file.metadata()?;
    ensure!(
        metadata.is_file() && metadata.len() <= limit as u64,
        "invalid artifact"
    );
    let opened = fs::read_link(format!("/proc/self/fd/{}", file.as_raw_fd()))?;
    ensure!(opened.starts_with(directory), "invalid artifact location");
    let mut bytes = Vec::new();
    file.take(limit as u64).read_to_end(&mut bytes)?;
    Ok(bytes)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_script_hands_over_only_its_own_files() {
        let directory = tempfile::tempdir().unwrap();
        let directory = directory.path().canonicalize().unwrap();
        let own = directory.join("own.png");
        fs::write(&own, "png").unwrap();
        assert_eq!(read(&directory, &own, 3).unwrap(), b"png");
        assert!(read(&directory, &own, 2).is_err());
        let link = directory.join("link.png");
        std::os::unix::fs::symlink("/etc/passwd", &link).unwrap();
        assert!(read(&directory, &link, 1 << 20).is_err());
        assert!(read(&directory, Path::new("/etc/passwd"), 1 << 20).is_err());
    }
}
