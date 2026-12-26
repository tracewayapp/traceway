//! Files too large for a database: replays, source maps, profiles, screenshots. They are kept on the
//! server's disk, or in a bucket that every server of the instance shares.

pub mod aws;
mod s3;

use std::{
    fs::{self, Permissions},
    io::{self, ErrorKind, Write},
    os::unix::fs::PermissionsExt,
    path::{Component, Path, PathBuf},
    sync::{Mutex, OnceLock, mpsc},
    thread,
    time::Duration,
};

use anyhow::{Context, Result, bail, ensure};

use crate::{config, monitoring, unwind};

static REMOTE: OnceLock<s3::Store> = OnceLock::new();
static BACKGROUND: OnceLock<mpsc::SyncSender<Upload>> = OnceLock::new();

/// For a whole transfer with its repetitions: a debug file may be 250 MB.
const TIMEOUT: Duration = Duration::from_secs(300);
const BACKGROUND_WORKERS: usize = 16;
const BACKGROUND_QUEUE: usize = 256;

struct Upload {
    key: String,
    data: Vec<u8>,
    context: &'static str,
}

pub fn init() -> Result<()> {
    match config::text("STORAGE_TYPE").as_deref() {
        None | Some("local") => fs::create_dir_all(root())?,
        Some("s3") => {
            let store = s3::Store::from_environment()?;
            ensure!(REMOTE.set(store).is_ok(), "the storage is set up already");
        }
        Some(other) => bail!("unknown STORAGE_TYPE: {other}"),
    }
    Ok(())
}

fn root() -> PathBuf {
    config::text("STORAGE_PATH")
        .unwrap_or_else(|| "storage".into())
        .into()
}

/// The directory of the files, when they are on this server.
pub fn directory() -> Option<PathBuf> {
    REMOTE.get().is_none().then(root)
}

/// Whether a read failed because there is no such file.
pub fn not_found(error: &anyhow::Error) -> bool {
    error
        .downcast_ref::<io::Error>()
        .is_some_and(|error| error.kind() == ErrorKind::NotFound)
}

pub fn read(key: impl AsRef<Path>) -> Result<Vec<u8>> {
    read_within(key, TIMEOUT)
}

pub fn read_within(key: impl AsRef<Path>, timeout: Duration) -> Result<Vec<u8>> {
    let key = checked(key.as_ref())?;
    match REMOTE.get() {
        Some(remote) => remote.read(key, timeout),
        None => Ok(fs::read(root().join(key))?),
    }
}

pub fn write(key: impl AsRef<Path>, data: &[u8]) -> Result<()> {
    let key = checked(key.as_ref())?;
    match REMOTE.get() {
        Some(remote) => remote.write(key, data.to_vec(), TIMEOUT),
        None => write_file(&root().join(key), data),
    }
}

/// Queues a non-blocking archive write on a bounded worker pool so slow object storage cannot spawn
/// unbounded OS threads or stall ingest workers.
pub fn write_background(key: String, data: Vec<u8>, context: &'static str) {
    let sender = BACKGROUND.get_or_init(|| {
        let (tx, rx) = mpsc::sync_channel::<Upload>(BACKGROUND_QUEUE);
        let rx = std::sync::Arc::new(Mutex::new(rx));
        for _ in 0..BACKGROUND_WORKERS {
            let rx = rx.clone();
            let _ = thread::Builder::new().spawn(move || {
                loop {
                    let job = {
                        let guard = rx.lock().unwrap_or_else(|e| e.into_inner());
                        guard.recv()
                    };
                    let Ok(job) = job else { break };
                    unwind::tick(|| {
                        if let Err(e) = write(&job.key, &job.data) {
                            monitoring::capture(format!(
                                "failed to write {} (key={}): {e:#}",
                                job.context, job.key
                            ));
                        }
                    });
                }
            });
        }
        tx
    });
    if let Err(error) = sender.try_send(Upload { key, data, context }) {
        let dropped = match error {
            mpsc::TrySendError::Full(u) | mpsc::TrySendError::Disconnected(u) => u,
        };
        monitoring::capture(format!(
            "dropped {} upload (key={}): background upload queue is full",
            dropped.context, dropped.key
        ));
    }
}

/// Deletes a file, if it is there.
pub fn delete(key: impl AsRef<Path>) -> Result<()> {
    let key = checked(key.as_ref())?;
    let deleted = match REMOTE.get() {
        Some(remote) => remote.delete(key, TIMEOUT),
        None => fs::remove_file(root().join(key)).map_err(Into::into),
    };
    match deleted {
        Err(e) if !not_found(&e) => Err(e),
        _ => Ok(()),
    }
}

/// A key names something below the root, whatever a client put into it.
fn checked(key: &Path) -> Result<&str> {
    let is_below = key.components().all(|c| matches!(c, Component::Normal(_)));
    ensure!(is_below && key.file_name().is_some(), "invalid storage key");
    key.to_str().context("a storage key is not valid UTF-8")
}

/// Readers find the old file or the new one, never a part.
fn write_file(path: &Path, data: &[u8]) -> Result<()> {
    let directory = path.parent().context("a file without a directory")?;
    fs::create_dir_all(directory)?;
    // Not the 0600 of a temporary file: the next server on this directory may run as another user.
    let mut file = tempfile::Builder::new()
        .permissions(Permissions::from_mode(0o644))
        .tempfile_in(directory)?;
    file.write_all(data)?;
    file.persist(path)?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_key_stays_below_the_root() {
        for key in ["", "/etc/passwd", "a/../../b", "..", "./a"] {
            assert!(checked(Path::new(key)).is_err(), "{key}");
        }
        assert_eq!(checked(Path::new("a/b.json")).unwrap(), "a/b.json");
    }

    #[test]
    fn a_stored_file_is_readable_by_others() {
        let dir = tempfile::tempdir().unwrap();
        write_file(&dir.path().join("deep/stored"), b"{}").unwrap();
        fs::write(dir.path().join("plain"), b"{}").unwrap();
        let mode = |name| {
            let file = fs::metadata(dir.path().join(name)).unwrap();
            file.permissions().mode() & 0o644
        };
        assert_eq!(mode("deep/stored"), mode("plain"));
    }

    #[test]
    fn a_missing_file_is_told_apart() {
        let missing = fs::read("/nowhere/404").map_err(anyhow::Error::from);
        assert!(not_found(&missing.unwrap_err()));
        assert!(!not_found(&anyhow::anyhow!("object storage returned 404")));
    }
}
