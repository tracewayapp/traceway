//! How much work of a kind the server takes on at once. What is over waits for a while, and is then
//! refused with a 503 the sender retries after.

use std::{
    env,
    sync::{
        Arc,
        atomic::{AtomicU64, Ordering},
    },
    thread,
    time::{Duration, Instant},
};

use tokio::{
    sync::{OwnedSemaphorePermit, Semaphore},
    time,
};

use crate::{
    error::{Error, Result, err},
    ext, monitoring,
};

/// Uploads that wait for the same commit, or for the same answer of ClickHouse, cost little memory while
/// they are small, so there may be many of them.
const DEFAULT_SLOTS_PER_CPU: usize = 16;
/// The most slots of one upload.
const LARGEST: usize = 4;
/// An upload takes another slot for each of these it has, as it was sent.
const BYTES_PER_SLOT: usize = 128 << 10;
const DEFAULT_WAIT: u32 = 5;
const DEFAULT_BUDGET: usize = 64 << 20;

pub struct Admission {
    pub rejected: AtomicU64,
    name: &'static str,
    capacity: usize,
    /// Whether one that is larger takes several slots.
    weighs: bool,
    slots: Arc<Semaphore>,
    waiters: Semaphore,
    wait: Duration,
    message: &'static str,
    /// The seconds after which a refused sender comes back.
    retry: u64,
    /// The bytes of bodies that may be read before they have a slot.
    budget: Arc<Semaphore>,
    /// The most of them for one body.
    share: usize,
}

impl Admission {
    fn new(name: &'static str, capacity: usize, message: &'static str, retry: u64) -> Self {
        Self {
            rejected: AtomicU64::default(),
            name,
            capacity,
            weighs: false,
            slots: Arc::new(Semaphore::new(capacity)),
            waiters: Semaphore::new((16 * capacity).max(64)),
            wait: Duration::ZERO,
            message,
            retry,
            budget: Arc::new(Semaphore::new(0)),
            share: 0,
        }
    }

    fn waiting(self, wait: Duration) -> Self {
        Self { wait, ..self }
    }

    /// Counts large ones several times. As many of them can wait as when each had a slot.
    fn weighing(self) -> Self {
        Self {
            weighs: true,
            waiters: Semaphore::new((16 * self.capacity / LARGEST).max(64)),
            ..self
        }
    }

    fn prefetching(self, budget: usize) -> Self {
        Self {
            budget: Arc::new(Semaphore::new(budget)),
            share: budget / 4,
            ..self
        }
    }

    pub fn ingest() -> Self {
        let per_cpu = setting("INGEST_SLOTS_PER_CPU").filter(|slots| (1..=1024).contains(slots));
        let per_cpu = per_cpu
            .or_else(ext::ingest_slots_per_cpu)
            .unwrap_or(DEFAULT_SLOTS_PER_CPU);
        // Whoever says how many there may be means uploads, whatever their size.
        let counted = configured("INGEST_MAX_CONCURRENT");
        let capacity = counted.unwrap_or_else(|| for_each_cpu(per_cpu, LARGEST));
        let wait = setting("INGEST_ADMISSION_WAIT_SECONDS").unwrap_or(DEFAULT_WAIT);
        let budget = setting::<usize>("INGEST_PREFETCH_BUDGET_MB")
            .and_then(|megabytes| megabytes.checked_mul(1 << 20))
            .filter(|budget| *budget <= Semaphore::MAX_PERMITS);
        let gate = Self::new("ingest", capacity, "ingest saturated, retry later", 2)
            .waiting(Duration::from_secs(wait.into()))
            .prefetching(budget.unwrap_or(DEFAULT_BUDGET));
        match counted {
            Some(_) => gate,
            None => gate.weighing(),
        }
    }

    /// Source maps and debug files.
    pub fn uploads() -> Self {
        let capacity = capacity("UPLOAD_MAX_CONCURRENT", 0, 4);
        Self::new("upload", capacity, "upload queue saturated, retry later", 2)
            .waiting(Duration::from_secs(30))
    }

    /// SDKs asking for their configuration.
    pub fn polls() -> Self {
        let capacity = capacity("OPAMP_MAX_CONCURRENT", 4, 8);
        Self::new("opamp", capacity, "remote config is busy, retry later", 60)
            .waiting(Duration::from_secs(1))
    }

    pub fn client_metrics() -> Self {
        let capacity = capacity("CLIENT_METRICS_MAX_CONCURRENT", 64, 256);
        Self::new("client_metrics", capacity, "metrics ingest is busy", 60)
    }

    /// Room to read a body of `length` bytes before it has a slot, so that a slow sender does not
    /// hold one meanwhile.
    pub fn prefetch(&self, length: &str, max: usize) -> Option<OwnedSemaphorePermit> {
        let skip = |reason: &str| {
            monitoring::request_attr("ingest.body.prefetch_skipped", reason);
            monitoring::count("traceway.ingest.prefetch.skipped", 1, &[("reason", reason)]);
            None
        };
        let Some(length) = length.parse::<usize>().ok().filter(|length| *length > 0) else {
            return skip("no_length");
        };
        if length > max.min(self.share) {
            return skip("too_large");
        }
        let reserve = |length| self.budget.clone().try_acquire_many_owned(length).ok();
        let Some(permit) = u32::try_from(length).ok().and_then(reserve) else {
            return skip("budget_full");
        };
        let total = self.share * 4;
        let used = total.saturating_sub(self.budget.available_permits());
        monitoring::max(
            "traceway.ingest.prefetch.budget_used_pcnt",
            percent(used, total),
            &[],
        );
        Some(permit)
    }

    /// How many slots an upload of `bytes` takes. Without its length it may be a large one.
    fn weight(&self, bytes: Option<usize>) -> u32 {
        let slots = match bytes {
            _ if !self.weighs => 1,
            Some(bytes) => bytes.div_ceil(BYTES_PER_SLOT).clamp(1, LARGEST),
            None => LARGEST,
        };
        slots as u32
    }

    /// Waits for a slot. Self-monitoring keeps the longest wait and the most slots in use.
    pub async fn acquire(&self) -> Result<OwnedSemaphorePermit> {
        self.acquire_for(Some(0)).await
    }

    /// Waits for the slots of an upload of `bytes`, if it says how many it has.
    pub async fn acquire_for(&self, bytes: Option<usize>) -> Result<OwnedSemaphorePermit> {
        let span = monitoring::start_span("admission.wait");
        if let Some(span) = &span {
            let capacity = self.capacity.to_string();
            span.set(monitoring::string("admission.capacity", capacity));
        }
        let started = Instant::now();
        let slot = self.admit(self.weight(bytes)).await;
        if let Some(span) = span {
            span.end();
        }
        let slot = slot?;
        let gate = [("gate", self.name)];
        let used = self.capacity - self.slots.available_permits();
        let waited = started.elapsed().as_secs_f64() * 1000.0;
        monitoring::max(
            "traceway.admission.in_use_pcnt",
            percent(used, self.capacity),
            &gate,
        );
        monitoring::max("traceway.admission.wait_ms", waited, &gate);
        Ok(slot)
    }

    async fn admit(&self, weight: u32) -> Result<OwnedSemaphorePermit> {
        if let Ok(slot) = self.slots.clone().try_acquire_many_owned(weight) {
            return Ok(slot);
        }
        if self.wait.is_zero() {
            return Err(self.refuse());
        }
        let _waiting = self.waiters.try_acquire().map_err(|_| self.refuse())?;
        match time::timeout(self.wait, self.slots.clone().acquire_many_owned(weight)).await {
            Ok(Ok(slot)) => Ok(slot),
            Ok(Err(_)) | Err(_) => Err(self.refuse()),
        }
    }

    fn refuse(&self) -> Error {
        self.rejected.fetch_add(1, Ordering::Relaxed);
        err(503, self.message).retry_after(self.retry)
    }
}

fn setting<T: std::str::FromStr>(name: &str) -> Option<T> {
    env::var(name).ok()?.trim().parse().ok()
}

/// What `name` says, or `per_cpu` slots for each processor and `minimum` in all.
fn capacity(name: &str, per_cpu: usize, minimum: usize) -> usize {
    configured(name).unwrap_or_else(|| for_each_cpu(per_cpu, minimum))
}

fn configured(name: &str) -> Option<usize> {
    let most = Semaphore::MAX_PERMITS / 16;
    setting(name).filter(|slots| (1..=most).contains(slots))
}

fn for_each_cpu(slots: usize, minimum: usize) -> usize {
    let cpus = thread::available_parallelism().map_or(1, usize::from);
    (slots * cpus).max(minimum)
}

fn percent(used: usize, total: usize) -> f64 {
    100.0 * used as f64 / total.max(1) as f64
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn capacity_recovers_and_waiters_are_bounded() {
        let gate = Admission {
            waiters: Semaphore::new(1),
            ..Admission::new("test", 1, "busy", 2)
                .waiting(Duration::from_millis(10))
                .prefetching(4)
        };
        assert!(gate.prefetch("2", 5).is_none());
        let reservations: Vec<_> = (0..4).map(|_| gate.prefetch("1", 1).unwrap()).collect();
        assert!(gate.prefetch("1", 1).is_none());
        drop(reservations);
        assert!(gate.prefetch("1", 1).is_some());

        let slot = gate.acquire().await.unwrap();
        let queued = gate.waiters.try_acquire().unwrap();
        assert_eq!(gate.acquire().await.unwrap_err().status(), 503);
        drop(queued);
        assert_eq!(gate.acquire().await.unwrap_err().status(), 503);
        drop(slot);
        assert!(gate.acquire().await.is_ok());
    }

    #[tokio::test]
    async fn large_uploads_take_several_slots() {
        const KB: usize = 1 << 10;
        let gate = Admission::new("test", 8, "busy", 2).weighing();
        for (bytes, slots) in [
            (Some(0), 1),
            (Some(128 * KB), 1),
            (Some(128 * KB + 1), 2),
            (Some(300 * KB), 3),
            (Some(10 << 20), 4),
            (None, 4),
        ] {
            let held = gate.acquire_for(bytes).await.unwrap();
            assert_eq!(held.num_permits(), slots, "{bytes:?}");
        }
        let large = gate.acquire_for(None).await.unwrap();
        let small = gate.acquire_for(Some(KB)).await.unwrap();
        assert!(gate.acquire_for(None).await.is_err());
        drop((large, small));
        assert!(gate.acquire_for(None).await.is_ok());
        let counting = Admission::new("test", 8, "busy", 2);
        assert_eq!(counting.weight(None), 1);
    }
}
