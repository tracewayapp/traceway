//! Compiled symbol files in memory, shared by every request: at most one build of a file at a
//! time, the least recently used dropped first, and a file that is missing or broken left alone
//! for a while instead of being asked for with every exception.

use std::{
    collections::HashMap,
    env,
    path::Path,
    sync::{
        Arc, Condvar, LazyLock, Mutex,
        atomic::{AtomicBool, Ordering},
    },
    time::{Duration, Instant},
};

use super::r8;
use crate::{monitoring, readers, storage, unwind::Lock};

const READ_TIMEOUT: Duration = Duration::from_secs(5);
/// Short, because another server's upload reaches this one only when the refusal ends, and until
/// then the raw stacks form issues of their own.
const MISSING: Duration = Duration::from_secs(5);
const FAILED: Duration = Duration::from_secs(15);
const LONGEST: Duration = Duration::from_secs(60);
const MAX_REFUSED: usize = 10_000;

pub enum Artifact {
    Index(Vec<u8>),
    Mapping(r8::Mapping),
}
impl Artifact {
    fn size(&self) -> usize {
        match self {
            Artifact::Index(data) => data.len(),
            Artifact::Mapping(mapping) => mapping.size(),
        }
    }
    pub fn index(&self) -> &[u8] {
        match self {
            Artifact::Index(data) => data,
            Artifact::Mapping(_) => &[],
        }
    }
}

pub enum Fail {
    Missing,
    Broken(String),
}
/// A stored file, read within the time an exception may wait for it.
pub fn read(key: &str) -> Result<Vec<u8>, Fail> {
    storage::read_within(key, READ_TIMEOUT).map_err(|e| {
        if storage::not_found(&e) {
            Fail::Missing
        } else {
            Fail::Broken(format!("reading {key}: {e:#}"))
        }
    })
}

/// A build under way: whoever else needs the file waits for it.
#[derive(Default)]
pub struct Build {
    result: Mutex<Option<Option<Arc<Artifact>>>>,
    done: Condvar,
    /// The file was replaced since the build began.
    stale: AtomicBool,
}
impl Build {
    fn wait(&self) -> Option<Arc<Artifact>> {
        let mut result = self.result.guard();
        loop {
            if let Some(result) = &*result {
                return result.clone();
            }
            result = self.done.wait(result).unwrap_or_else(|e| e.into_inner())
        }
    }
    fn stale(&self) -> bool {
        self.stale.load(Ordering::SeqCst)
    }
    /// Keeps a new index beside the file it was built from, unless that has been replaced.
    pub fn save(&self, key: &str, index: &[u8]) {
        count(|c| c.builds += 1);
        if self.stale() {
            return;
        }
        if let Err(e) = storage::write(key, index) {
            monitoring::capture_error("saving a symbol index", format!("{e:#}"))
        }
        if self.stale()
            && let Err(e) = storage::delete(key)
        {
            monitoring::capture_error("deleting a stale symbol index", format!("{e:#}"))
        }
    }
}

struct Refusal {
    until: Instant,
    failures: u32,
}
#[derive(Default, Clone)]
pub struct Counts {
    pub hits: u64,
    pub misses: u64,
    pub evictions: u64,
    pub failures: u64,
    pub not_found: u64,
    pub negative_hits: u64,
    pub store_hits: u64,
    pub builds: u64,
}
pub struct Stats {
    pub entries: usize,
    pub bytes: usize,
    pub refused: usize,
    pub parse_ms: f64,
    pub counts: Counts,
}
struct Cache {
    entries: HashMap<String, (Arc<Artifact>, usize, u64)>,
    building: HashMap<String, Arc<Build>>,
    refused: HashMap<String, Refusal>,
    bytes: usize,
    tick: u64,
    max_entries: usize,
    max_bytes: usize,
    counts: Counts,
    parse_ms: f64,
    unreported: u64,
    reported: Option<Instant>,
}
static CACHE: LazyLock<Mutex<Cache>> = LazyLock::new(|| {
    let positive = |key: &str, default: usize| {
        env::var(key)
            .ok()
            .and_then(|v| v.parse::<usize>().ok())
            .filter(|n| *n > 0)
            .unwrap_or(default)
    };
    Mutex::new(Cache::new(
        positive("SOURCEMAP_CACHE_MAX_ENTRIES", 200),
        positive("SOURCEMAP_CACHE_MAX_BYTES_MB", 500).saturating_mul(1 << 20),
    ))
});

impl Cache {
    fn new(max_entries: usize, max_bytes: usize) -> Self {
        Cache {
            entries: HashMap::new(),
            building: HashMap::new(),
            refused: HashMap::new(),
            bytes: 0,
            tick: 0,
            max_entries,
            max_bytes,
            counts: Counts::default(),
            parse_ms: 0.,
            unreported: 0,
            reported: None,
        }
    }
    fn get(&mut self, key: &str) -> Option<Arc<Artifact>> {
        self.tick += 1;
        let entry = self.entries.get_mut(key)?;
        entry.2 = self.tick;
        self.counts.hits += 1;
        Some(entry.0.clone())
    }
    fn insert(&mut self, key: &str, artifact: Arc<Artifact>) {
        self.remove(key);
        let size = artifact.size();
        if size > self.max_bytes {
            return;
        }
        self.tick += 1;
        self.bytes += size;
        self.entries
            .insert(key.to_owned(), (artifact, size, self.tick));
        while self.entries.len() > self.max_entries || self.bytes > self.max_bytes {
            let oldest = self.entries.iter().min_by_key(|(_, e)| e.2);
            let Some(oldest) = oldest.map(|(key, _)| key.clone()) else {
                break;
            };
            self.remove(&oldest);
            self.counts.evictions += 1
        }
    }
    fn remove(&mut self, key: &str) {
        if let Some((_, size, _)) = self.entries.remove(key) {
            self.bytes -= size
        }
    }
    fn refused(&mut self, key: &str) -> bool {
        let refused = self
            .refused
            .get(key)
            .is_some_and(|r| Instant::now() <= r.until);
        self.counts.negative_hits += u64::from(refused);
        refused
    }
    fn refuse(&mut self, key: &str, missing: bool) {
        if missing {
            self.counts.not_found += 1;
        } else {
            self.counts.failures += 1;
        }
        let now = Instant::now();
        if self.refused.len() >= MAX_REFUSED && !self.refused.contains_key(key) {
            self.refused.retain(|_, r| now <= r.until);
            let excess = (self.refused.len() + 1).saturating_sub(MAX_REFUSED);
            let extra: Vec<_> = self.refused.keys().take(excess).cloned().collect();
            for key in extra {
                self.refused.remove(&key);
            }
        }
        let refusal = self.refused.entry(key.to_owned()).or_insert(Refusal {
            until: now,
            failures: 0,
        });
        refusal.until = now
            + if missing {
                MISSING
            } else {
                refusal.failures += 1;
                (FAILED * (1 << (refusal.failures - 1).min(8))).min(LONGEST)
            }
    }
    /// How many loads failed since the last report, once a minute.
    fn report(&mut self) -> Option<u64> {
        self.unreported += 1;
        if self
            .reported
            .is_some_and(|at| at.elapsed() < Duration::from_secs(60))
        {
            return None;
        }
        self.reported = Some(Instant::now());
        Some(std::mem::take(&mut self.unreported))
    }
}

fn count(change: impl FnOnce(&mut Counts)) {
    change(&mut CACHE.guard().counts)
}

/// The compiled file at `key`, from memory or `load`; None when there is none to be had.
pub fn get(
    key: &str,
    load: impl FnOnce(&Build) -> Result<Artifact, Fail>,
) -> Option<Arc<Artifact>> {
    let build = {
        let mut cache = CACHE.guard();
        if cache.refused(key) {
            return None;
        }
        if let Some(found) = cache.get(key) {
            return Some(found);
        }
        // Either way this takes a while: a file is read from the storage, or another thread does so.
        readers::leave();
        if let Some(build) = cache.building.get(key).cloned() {
            drop(cache);
            let found = build.wait();
            count(|c| c.hits += u64::from(found.is_some()));
            return found;
        }
        cache.counts.misses += 1;
        let build = Arc::new(Build::default());
        cache.building.insert(key.to_owned(), build.clone());
        build
    };
    let started = Instant::now();
    let loaded = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| load(&build)))
        .unwrap_or_else(|_| Err(Fail::Broken(format!("loading {key} panicked"))))
        .map(Arc::new);
    let mut report = None;
    let found = {
        let mut cache = CACHE.guard();
        if cache
            .building
            .get(key)
            .is_some_and(|b| Arc::ptr_eq(b, &build))
        {
            cache.building.remove(key);
        }
        match loaded {
            Ok(artifact) => {
                cache.parse_ms = started.elapsed().as_secs_f64() * 1000.;
                if !build.stale() {
                    cache.refused.remove(key);
                    cache.insert(key, artifact.clone())
                }
                Some(artifact)
            }
            Err(fail) => {
                if !build.stale() {
                    cache.refuse(key, matches!(fail, Fail::Missing))
                }
                if let Fail::Broken(e) = fail {
                    report = cache.report().map(|n| (n, e))
                }
                None
            }
        }
    };
    *build.result.guard() = Some(found.clone());
    build.done.notify_all();
    if let Some((n, e)) = report {
        monitoring::capture_error(
            &format!("symbolication artifact loads failed {n} time(s) since last report"),
            &e,
        )
    }
    found
}

/// The index stored at `key` by either server, else the one `build` compiles, which is stored.
pub fn index(
    key: &str,
    valid: fn(&[u8]) -> bool,
    build: impl FnOnce() -> Result<Vec<u8>, Fail>,
) -> Option<Arc<Artifact>> {
    get(key, |state| {
        let mut save = true;
        match read(key) {
            Ok(data) if valid(&data) => {
                count(|c| c.store_hits += 1);
                return Ok(Artifact::Index(data));
            }
            Ok(_) | Err(Fail::Missing) => {}
            Err(Fail::Broken(e)) => {
                save = false;
                monitoring::capture_error("reading a symbol index, rebuilding it", &e)
            }
        }
        let data = build()?;
        if save {
            state.save(key, &data)
        }
        Ok(Artifact::Index(data))
    })
}

/// Forgets a file that was replaced, whatever became of it: held, being built or refused.
pub fn invalidate(key: &str) {
    let mut cache = CACHE.guard();
    cache.refused.remove(key);
    cache.remove(key);
    if let Some(build) = cache.building.remove(key) {
        build.stale.store(true, Ordering::SeqCst)
    }
}

/// The Go server keeps indexes on its own disk with SOURCEMAP_CACHE_TYPE=disk. An old one there
/// would hide this upload once an installation goes back to it.
pub fn drop_from_disk(key: &str) {
    if env::var("SOURCEMAP_CACHE_TYPE").as_deref() != Ok("disk") {
        return;
    }
    let directory = env::var("SOURCEMAP_DISK_CACHE_PATH")
        .ok()
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| "./twcache".into());
    if let Err(e) = std::fs::remove_file(Path::new(&directory).join(key))
        && e.kind() != std::io::ErrorKind::NotFound
    {
        monitoring::capture_error("deleting a stale symbol index from disk", e.to_string())
    }
}

pub fn stats() -> Stats {
    let cache = CACHE.guard();
    Stats {
        entries: cache.entries.len(),
        bytes: cache.bytes,
        refused: cache.refused.len(),
        parse_ms: cache.parse_ms,
        counts: cache.counts.clone(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::AtomicUsize;

    fn data(n: usize) -> Arc<Artifact> {
        Arc::new(Artifact::Index(vec![0; n]))
    }

    #[test]
    fn evicts_least_recently_used_within_limits() {
        let mut cache = Cache::new(2, 100);
        cache.insert("a", data(10));
        cache.insert("b", data(10));
        assert!(cache.get("a").is_some());
        cache.insert("c", data(10));
        assert!(cache.get("b").is_none());
        assert!(cache.get("a").is_some());
        cache.insert("d", data(85));
        assert!(cache.get("c").is_none());
        assert_eq!(cache.bytes, 95);
        cache.insert("huge", data(101));
        assert!(cache.get("huge").is_none());
        cache.remove("d");
        cache.remove("a");
        assert_eq!((cache.entries.len(), cache.bytes), (0, 0));
        assert_eq!(cache.counts.evictions, 2);
    }

    #[test]
    fn many_requests_for_one_file_build_it_once() {
        let builds = AtomicUsize::new(0);
        std::thread::scope(|scope| {
            for _ in 0..16 {
                scope.spawn(|| {
                    let found = get("test/once", |_| {
                        builds.fetch_add(1, Ordering::SeqCst);
                        std::thread::sleep(Duration::from_millis(50));
                        Ok(Artifact::Index(vec![1]))
                    });
                    assert_eq!(found.unwrap().index(), [1]);
                });
            }
        });
        assert_eq!(builds.load(Ordering::SeqCst), 1);
    }

    #[test]
    fn a_missing_file_is_asked_for_once_until_it_is_uploaded() {
        let asked = AtomicUsize::new(0);
        let missing = |_: &Build| {
            asked.fetch_add(1, Ordering::SeqCst);
            Err(Fail::Missing)
        };
        assert!(get("test/missing", missing).is_none());
        assert!(get("test/missing", missing).is_none());
        assert_eq!(asked.load(Ordering::SeqCst), 1);
        invalidate("test/missing");
        let found = get("test/missing", |_| Ok(Artifact::Index(vec![2])));
        assert_eq!(found.unwrap().index(), [2]);
    }

    #[test]
    fn a_refusal_ends_soon_enough_for_an_upload_through_another_server() {
        let mut cache = Cache::new(1, 1);
        let left = |cache: &Cache| cache.refused["a"].until - Instant::now();
        for _ in 0..20 {
            cache.refuse("a", true);
        }
        assert!(left(&cache) <= Duration::from_secs(5));
        for _ in 0..20 {
            cache.refuse("a", false);
        }
        assert!(left(&cache) <= Duration::from_secs(60));
    }

    #[test]
    fn a_build_that_panics_or_is_overtaken_by_an_upload_is_not_kept() {
        assert!(get("test/panic", |_| panic!("broken")).is_none());
        let old = get("test/overtaken", |_| {
            invalidate("test/overtaken");
            Ok(Artifact::Index(vec![1]))
        });
        assert_eq!(old.unwrap().index(), [1]);
        let new = get("test/overtaken", |_| Ok(Artifact::Index(vec![2])));
        assert_eq!(new.unwrap().index(), [2]);
    }
}
