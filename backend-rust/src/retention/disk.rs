//! Old files on this server's disk: replays, uploaded profiles and what failed browser checks left.

use std::{
    fs, io,
    path::{self, Component, Path, PathBuf},
    sync::Arc,
    time::{Duration, SystemTime},
};

use super::{HOUR, days, every};
use crate::{app::App, monitoring, profiling, storage};

/// A directory below `STORAGE_PATH`, and the variable for how long its files are kept.
struct Kind {
    directory: &'static str,
    setting: &'static str,
    task: &'static str,
    /// In the log.
    name: &'static str,
}

const RECORDINGS: Kind = Kind {
    directory: "recordings",
    setting: "SESSION_RECORDING_RETENTION_DAYS",
    task: "retention.recordings",
    name: "session recording",
};
const PROFILES: Kind = Kind {
    directory: "profiles",
    setting: "PROFILE_RETENTION_DAYS",
    task: "retention.profile_archives",
    name: "profile raw archive",
};
const SYNTHETICS: Kind = Kind {
    directory: "synthetics",
    setting: "SYNTHETICS_SCREENSHOT_RETENTION_DAYS",
    task: "retention.synthetics_artifacts",
    name: "synthetics screenshot",
};

pub fn start(app: &Arc<App>) {
    let Some(storage) = storage::directory() else {
        return;
    };
    let mut kinds = vec![RECORDINGS, SYNTHETICS];
    if profiling::archives() {
        kinds.push(PROFILES);
    }
    let cleanups: Vec<_> = kinds
        .into_iter()
        .filter_map(|kind| Cleanup::new(kind, &storage))
        .collect();
    every(app, HOUR, move |_| cleanups.iter().for_each(Cleanup::run));
}

struct Cleanup {
    kind: Kind,
    path: PathBuf,
    days: u32,
}

impl Cleanup {
    /// Nothing when the files are kept forever, or are in a place where deleting is too dangerous.
    fn new(kind: Kind, storage: &Path) -> Option<Self> {
        let Kind {
            directory,
            setting,
            name,
            ..
        } = kind;
        let Some(days) = days(setting) else {
            monitoring::log(&format!("The {name} disk cleanup is off ({setting}=0)"));
            return None;
        };
        // As the storage does, which lets the system follow links before it goes up a directory.
        let storage = fs::canonicalize(storage).or_else(|_| path::absolute(storage));
        let path = normalized(&storage.ok()?.join(directory));
        if !is_safe(&path) {
            monitoring::capture(format!(
                "retention: refusing to clean shallow {directory} dir {path:?} — set STORAGE_PATH to a dedicated directory"
            ));
            return None;
        }
        monitoring::log(&format!(
            "Starting {name} disk cleanup worker (TTL: {days} days, dir: {})",
            path.display()
        ));
        Some(Self { kind, path, days })
    }

    fn run(&self) {
        monitoring::task(self.kind.task, |task| {
            let removed = self.remove_old();
            if removed == 0 {
                task.skip();
                return;
            }
            monitoring::log(&format!(
                "Disk cleanup removed {removed} file(s) older than {} day(s) under {}",
                self.days,
                self.path.display()
            ));
        });
    }

    fn remove_old(&self) -> usize {
        let age = Duration::from_secs(u64::from(self.days) * 86_400);
        let Some(cutoff) = SystemTime::now().checked_sub(age) else {
            return 0;
        };
        match self.path.symlink_metadata() {
            Err(e) if e.kind() == io::ErrorKind::NotFound => return 0,
            Ok(metadata) if !metadata.is_dir() => {
                monitoring::capture(format!(
                    "retention: cleanup path {} is not a directory",
                    self.path.display()
                ));
                return 0;
            }
            _ => {}
        }
        let mut sweep = Sweep { cutoff, removed: 0 };
        sweep.directory(&self.path);
        sweep.removed
    }
}

/// Removes files, and the directories that are empty then. A symlink is left alone: it may lead anywhere.
struct Sweep {
    cutoff: SystemTime,
    removed: usize,
}

impl Sweep {
    /// What cannot be read or removed is reported, and does not keep the rest.
    fn directory(&mut self, path: &Path) {
        let entries = match fs::read_dir(path) {
            Ok(entries) => entries,
            Err(e) => return report(path, &e),
        };
        for entry in entries {
            let result = entry.and_then(|entry| self.entry(&entry));
            if let Err(e) = result {
                report(path, &e);
            }
        }
    }

    fn entry(&mut self, entry: &fs::DirEntry) -> io::Result<()> {
        let path = entry.path();
        let metadata = entry.metadata()?;
        if metadata.is_dir() {
            self.directory(&path);
            // Fails unless it is empty.
            fs::remove_dir(&path).ok();
        } else if metadata.is_file() && metadata.modified()? < self.cutoff {
            fs::remove_file(&path)?;
            self.removed += 1;
        }
        Ok(())
    }
}

fn report(path: &Path, error: &io::Error) {
    monitoring::capture(format!(
        "retention: cleaning {} failed: {error}",
        path.display()
    ));
}

/// The path without `.` and `..`, whether it exists or not.
fn normalized(path: &Path) -> PathBuf {
    let mut normalized = PathBuf::new();
    for component in path.components() {
        match component {
            Component::CurDir => {}
            Component::ParentDir => {
                normalized.pop();
            }
            other => normalized.push(other),
        }
    }
    normalized
}

/// Every old file below the directory is deleted, so it must never be the root of the file system or a
/// top-level directory.
fn is_safe(path: &Path) -> bool {
    let names = path
        .components()
        .filter(|component| matches!(component, Component::Normal(_)));
    path.is_absolute() && names.count() >= 2
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn shallow_directories_are_not_cleaned() {
        for (path, expected) in [
            ("/recordings", false),
            ("/tmp/../recordings", false),
            ("/", false),
            ("recordings/x", false),
            ("/srv/recordings", true),
            ("/srv/./storage/../storage/recordings", true),
        ] {
            assert_eq!(is_safe(&normalized(Path::new(path))), expected, "{path}");
        }
        assert_eq!(normalized(Path::new("/a/b/../c/./d")), Path::new("/a/c/d"));
    }

    #[test]
    fn only_old_files_and_empty_directories_go() {
        let root = tempfile::tempdir().unwrap();
        let at = |name: &str| root.path().join(name);
        for name in ["old/deep/a", "new/b", "mixed/old", "mixed/new"] {
            fs::create_dir_all(at(name).parent().unwrap()).unwrap();
            fs::write(at(name), "x").unwrap();
        }
        let now = SystemTime::now();
        for name in ["old/deep/a", "mixed/old"] {
            let file = fs::File::options().write(true).open(at(name)).unwrap();
            file.set_modified(now - Duration::from_secs(7200)).unwrap();
        }
        std::os::unix::fs::symlink(at("mixed"), at("old/deep/link")).unwrap();
        let mut sweep = Sweep {
            cutoff: now - Duration::from_secs(3600),
            removed: 0,
        };
        sweep.directory(root.path());
        assert_eq!(sweep.removed, 2);
        assert!(at("new/b").exists() && at("mixed/new").exists());
        assert!(!at("mixed/old").exists() && !at("old/deep/a").exists());
        assert!(at("old/deep/link").is_symlink());
    }
}
