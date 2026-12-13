use super::*;
use tokio::sync::{OwnedSemaphorePermit, Semaphore};

pub struct Admission {
    pub rejected: std::sync::atomic::AtomicU64,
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
            Self::capacity("UPLOAD_MAX_CONCURRENT", 0, 4),
            30,
            0,
            "upload queue saturated, retry later",
            2,
        )
    }
    pub fn polls() -> Self {
        Self::new(
            Self::capacity("OPAMP_MAX_CONCURRENT", 4, 8),
            1,
            0,
            "remote config is busy, retry later",
            60,
        )
    }
    pub fn client_slots() -> Self {
        Self::new(
            Self::capacity("CLIENT_METRICS_MAX_CONCURRENT", 64, 256),
            0,
            0,
            "metrics ingest is busy",
            60,
        )
    }
    pub fn from_env() -> Self {
        let capacity = Self::capacity("INGEST_MAX_CONCURRENT", 4, 4);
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
            capacity,
            seconds,
            budget,
            "ingest saturated, retry later",
            2,
        )
    }
    fn new(
        capacity: usize,
        seconds: u32,
        budget: usize,
        message: &'static str,
        retry: u64,
    ) -> Self {
        Self {
            rejected: Default::default(),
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
        let n = length.parse::<usize>().ok()?;
        if n == 0 || n > max.min(self.share) {
            return None;
        }
        self.budget
            .clone()
            .try_acquire_many_owned(n.try_into().ok()?)
            .ok()
    }

    pub async fn acquire(&self) -> Result<OwnedSemaphorePermit> {
        let busy = || {
            self.rejected
                .fetch_add(1, std::sync::atomic::Ordering::Relaxed);
            Error(503, self.message.into(), Some(self.retry))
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
        assert_eq!(gate.acquire().await.unwrap_err().0, 503);
        drop(queued);
        assert_eq!(gate.acquire().await.unwrap_err().0, 503);
        drop(permit);
        assert!(gate.acquire().await.is_ok());
    }
}
