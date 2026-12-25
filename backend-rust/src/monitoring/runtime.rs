//! What this process uses: CPU time, memory and threads, and how busy Tokio's workers are.

use std::{
    fs,
    sync::{Mutex, atomic::Ordering},
    time::Duration,
};

use opentelemetry_proto::tonic::metrics::v1::{
    AggregationTemporality::{Cumulative, Delta},
    Metric,
    number_data_point::Value,
};
use tokio::runtime::Handle;

use super::{
    metrics::{Interval, observe, point, sum},
    span::BLOCKING,
};
use crate::unwind::Lock;

/// Reports these metrics from now on.
pub fn start() {
    let tokio = Handle::try_current().ok();
    let cpu = Growth::default();
    let busy = Growth::default();
    observe(move |interval| {
        let level = |name, unit, value: i64| {
            let point = point(Value::AsInt(value), interval.process, interval.end);
            sum(name, unit, false, Cumulative, vec![point])
        };
        let mut metrics = Vec::new();
        if let Some(time) = cpu_time() {
            metrics.push(cpu.seconds("process.cpu.time", time, interval));
        }
        if let Some(bytes) = rss_bytes() {
            metrics.push(level("process.memory.usage", "By", bytes as i64));
        }
        if let Some(kibibytes) = status("VmSize:") {
            metrics.push(level("process.memory.virtual", "By", kibibytes * 1024));
        }
        if let Some(threads) = status("Threads:") {
            metrics.push(level("process.thread.count", "{thread}", threads));
        }
        if let Some(tokio) = &tokio {
            let runtime = tokio.metrics();
            let workers = runtime.num_workers();
            let worked = (0..workers)
                .map(|worker| runtime.worker_total_busy_duration(worker))
                .sum();
            for (name, unit, value) in [
                ("tokio.runtime.workers", "{thread}", workers),
                (
                    "tokio.runtime.tasks.alive",
                    "{task}",
                    runtime.num_alive_tasks(),
                ),
                (
                    "tokio.runtime.queue.depth",
                    "{task}",
                    runtime.global_queue_depth(),
                ),
                (
                    "tokio.runtime.blocking.in_flight",
                    "{task}",
                    BLOCKING.load(Ordering::Relaxed),
                ),
            ] {
                metrics.push(level(name, unit, value as i64));
            }
            metrics.push(busy.seconds("tokio.runtime.workers.busy_time", worked, interval));
        }
        metrics
    });
}

/// By how much a time that only grows has grown since it was last read.
#[derive(Default)]
struct Growth(Mutex<Duration>);

impl Growth {
    fn seconds(&self, name: &str, now: Duration, interval: Interval) -> Metric {
        let before = std::mem::replace(&mut *self.0.guard(), now);
        let grown = Value::AsDouble(now.saturating_sub(before).as_secs_f64());
        let point = point(grown, interval.start, interval.end);
        sum(name, "s", true, Delta, vec![point])
    }
}

fn status(key: &str) -> Option<i64> {
    let status = fs::read_to_string("/proc/self/status").ok()?;
    let value = status.lines().find_map(|line| line.strip_prefix(key))?;
    value.split_whitespace().next()?.parse().ok()
}

#[expect(unsafe_code)]
pub fn cpu_time() -> Option<Duration> {
    let mut usage = std::mem::MaybeUninit::<libc::rusage>::zeroed();
    // SAFETY: getrusage fills the struct it is handed.
    if unsafe { libc::getrusage(libc::RUSAGE_SELF, usage.as_mut_ptr()) } != 0 {
        return None;
    }
    // SAFETY: initialized by the successful call above.
    let usage = unsafe { usage.assume_init() };
    let time = |t: libc::timeval| Duration::new(t.tv_sec as u64, t.tv_usec as u32 * 1000);
    Some(time(usage.ru_utime) + time(usage.ru_stime))
}

#[expect(unsafe_code)]
pub fn rss_bytes() -> Option<u64> {
    let statm = fs::read_to_string("/proc/self/statm").ok()?;
    let pages: u64 = statm.split_whitespace().nth(1)?.parse().ok()?;
    // SAFETY: sysconf has no preconditions.
    let page = unsafe { libc::sysconf(libc::_SC_PAGESIZE) };
    Some(pages * u64::try_from(page).ok()?)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn readings_are_available() {
        assert!(rss_bytes().is_some_and(|bytes| bytes > 0));
        assert!(cpu_time().is_some());
        assert!(status("Threads:").is_some_and(|threads| threads > 0));
    }
}
