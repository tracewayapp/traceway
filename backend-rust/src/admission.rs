use super::*;
use tokio::sync::{OwnedSemaphorePermit, Semaphore};

pub struct Admission {
    pub rejected: std::sync::atomic::AtomicU64,
    name: &'static str,
    capacity: usize,
    slots: Arc<Semaphore>,
    budget: Arc<Semaphore>,
    share: usize,
    waiters: Semaphore,
    wait: Duration,
    message: &'static str,
    retry: u64,
}

impl Admission {
    fn capacity(name: &str, per_cpu: usize, minimum: usize) -> usize {
        env::var(name)
            .ok()
            .and_then(|v| v.trim().parse::<usize>().ok())
            .filter(|&n| n > 0 && n <= Semaphore::MAX_PERMITS / 16)
            .unwrap_or_else(|| {
                (per_cpu * std::thread::available_parallelism().map_or(1, usize::from)).max(minimum)
            })
    }
    pub fn uploads() -> Self {
        Self::new(
            "upload",
            Self::capacity("UPLOAD_MAX_CONCURRENT", 0, 4),
            30,
            0,
            "upload queue saturated, retry later",
            2,
        )
    }
    pub fn polls() -> Self {
        Self::new(
            "opamp",
            Self::capacity("OPAMP_MAX_CONCURRENT", 4, 8),
            1,
            0,
            "remote config is busy, retry later",
            60,
        )
    }
    pub fn client_slots() -> Self {
        Self::new(
            "client_metrics",
            Self::capacity("CLIENT_METRICS_MAX_CONCURRENT", 64, 256),
            0,
            0,
            "metrics ingest is busy",
            60,
        )
    }
    pub fn from_env() -> Self {
        // Go's middleware.IngestSlotsPerCPU, which an embedding application sets in its code.
        let per_cpu = env::var("INGEST_SLOTS_PER_CPU")
            .ok()
            .and_then(|v| v.trim().parse().ok())
            .filter(|n| (1..=1024).contains(n))
            .or_else(ext::ingest_slots_per_cpu)
            .unwrap_or(4);
        let capacity = Self::capacity("INGEST_MAX_CONCURRENT", per_cpu, 4);
        let seconds = env::var("INGEST_ADMISSION_WAIT_SECONDS")
            .ok()
            .and_then(|v| v.parse::<u32>().ok())
            .unwrap_or(5);
        let budget = env::var("INGEST_PREFETCH_BUDGET_MB")
            .ok()
            .and_then(|v| v.parse::<usize>().ok())
            .and_then(|v| v.checked_mul(1 << 20))
            .filter(|&v| v <= Semaphore::MAX_PERMITS)
            .unwrap_or(64 << 20);
        Self::new(
            "ingest",
            capacity,
            seconds,
            budget,
            "ingest saturated, retry later",
            2,
        )
    }
    fn new(
        name: &'static str,
        capacity: usize,
        seconds: u32,
        budget: usize,
        message: &'static str,
        retry: u64,
    ) -> Self {
        Self {
            rejected: Default::default(),
            name,
            capacity,
            budget: Arc::new(Semaphore::new(budget)),
            share: budget / 4,
            slots: Arc::new(Semaphore::new(capacity)),
            waiters: Semaphore::new((16 * capacity).max(64)),
            wait: Duration::from_secs(seconds.into()),
            message,
            retry,
        }
    }

    pub fn prefetch(&self, length: &str, max: usize) -> Option<OwnedSemaphorePermit> {
        let skip = |reason: &str| {
            monitoring::request_attr("ingest.body.prefetch_skipped", reason);
            monitoring::count("traceway.ingest.prefetch.skipped", 1, &[("reason", reason)]);
            None
        };
        let n = match length.parse::<usize>() {
            Ok(n) if n > 0 => n,
            _ => return skip("no_length"),
        };
        if n > max.min(self.share) {
            return skip("too_large");
        }
        let Some(permit) = n
            .try_into()
            .ok()
            .and_then(|n| self.budget.clone().try_acquire_many_owned(n).ok())
        else {
            return skip("budget_full");
        };
        let total = self.share * 4;
        monitoring::max(
            "traceway.ingest.prefetch.budget_used_pcnt",
            100. * total.saturating_sub(self.budget.available_permits()) as f64
                / total.max(1) as f64,
            &[],
        );
        Some(permit)
    }

    /// Go's admission gate: an admission.wait span, and per gate the largest share of slots in
    /// use and the longest wait of each export interval.
    pub async fn acquire(&self) -> Result<OwnedSemaphorePermit> {
        let span = monitoring::start_span("admission.wait");
        if let Some(span) = &span {
            span.set(monitoring::string(
                "admission.capacity",
                self.capacity.to_string(),
            ));
        }
        let started = Instant::now();
        let result = self.admit().await;
        if let Some(span) = span {
            span.end();
        }
        if result.is_ok() {
            let tags = [("gate", self.name)];
            let used = self.capacity - self.slots.available_permits();
            monitoring::max(
                "traceway.admission.in_use_pcnt",
                100. * used as f64 / self.capacity as f64,
                &tags,
            );
            monitoring::max(
                "traceway.admission.wait_ms",
                started.elapsed().as_micros() as f64 / 1000.,
                &tags,
            );
        }
        result
    }
    async fn admit(&self) -> Result<OwnedSemaphorePermit> {
        let busy = || {
            self.rejected
                .fetch_add(1, std::sync::atomic::Ordering::Relaxed);
            err(503, self.message).retry_after(self.retry)
        };
        if let Ok(permit) = self.slots.clone().try_acquire_owned() {
            return Ok(permit);
        }
        if self.wait.is_zero() {
            return Err(busy());
        }
        let _waiting = self.waiters.try_acquire().map_err(|_| busy())?;
        tokio::time::timeout(self.wait, self.slots.clone().acquire_owned())
            .await
            .map_err(|_| busy())?
            .map_err(|_| busy())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[tokio::test]
    async fn capacity_recovers_and_waiters_are_bounded() {
        let gate = Admission {
            rejected: Default::default(),
            name: "test",
            capacity: 1,
            budget: Arc::new(Semaphore::new(4)),
            share: 1,
            slots: Arc::new(Semaphore::new(1)),
            waiters: Semaphore::new(1),
            wait: Duration::from_millis(10),
            message: "busy",
            retry: 2,
        };
        assert!(gate.prefetch("2", 5).is_none());
        let reservations: Vec<_> = (0..4).map(|_| gate.prefetch("1", 1).unwrap()).collect();
        assert!(gate.prefetch("1", 1).is_none());
        drop(reservations);
        assert!(gate.prefetch("1", 1).is_some());
        let permit = gate.acquire().await.unwrap();
        let queued = gate.waiters.try_acquire().unwrap();
        assert_eq!(gate.acquire().await.unwrap_err().status(), 503);
        drop(queued);
        assert_eq!(gate.acquire().await.unwrap_err().status(), 503);
        drop(permit);
        assert!(gate.acquire().await.is_ok());
    }
}
