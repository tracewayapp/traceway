//! The Rust counterparts of Go's runtime metrics (go.goroutine.count, go.memory.used, ...):
//! the process' CPU time, memory and threads, and the tokio runtime's workers, tasks and queue.
use super::otel::{integer, number, observe as register, sum_metric};
use super::unwind::Lock;
use std::sync::{Mutex, atomic::Ordering};
use std::time::Duration;

fn proc_status(key: &str) -> Option<i64> {
    let status = std::fs::read_to_string("/proc/self/status").ok()?;
    let line = status.lines().find(|l| l.starts_with(key))?;
    line[key.len()..].split_whitespace().next()?.parse().ok()
}

pub fn observe() {
    let handle = tokio::runtime::Handle::try_current().ok();
    let previous_cpu = Mutex::new(None::<Duration>);
    let previous_busy = Mutex::new(None::<Duration>);
    register(move |started, previous, at| {
        let mut out = Vec::new();
        if let Some(cpu) = cpu_time()
            && let mut before = previous_cpu.guard()
        {
            let delta = before.map_or(cpu, |b| cpu.saturating_sub(b));
            *before = Some(cpu);
            out.push(sum_metric(
                "process.cpu.time",
                "s",
                true,
                false,
                vec![number(previous, at, delta.as_secs_f64(), &[])],
            ));
        }
        if let Some(rss) = rss_bytes() {
            out.push(sum_metric(
                "process.memory.usage",
                "By",
                false,
                true,
                vec![integer(started, at, rss as i64, &[])],
            ));
        }
        if let Some(kib) = proc_status("VmSize:") {
            out.push(sum_metric(
                "process.memory.virtual",
                "By",
                false,
                true,
                vec![integer(started, at, kib * 1024, &[])],
            ));
        }
        if let Some(threads) = proc_status("Threads:") {
            out.push(sum_metric(
                "process.thread.count",
                "{thread}",
                false,
                true,
                vec![integer(started, at, threads, &[])],
            ));
        }
        if let Some(handle) = &handle {
            let m = handle.metrics();
            let gauge = |name: &str, unit: &str, value: usize| {
                sum_metric(
                    name,
                    unit,
                    false,
                    true,
                    vec![integer(started, at, value as i64, &[])],
                )
            };
            out.push(gauge("tokio.runtime.workers", "{thread}", m.num_workers()));
            out.push(gauge(
                "tokio.runtime.tasks.alive",
                "{task}",
                m.num_alive_tasks(),
            ));
            out.push(gauge(
                "tokio.runtime.queue.depth",
                "{task}",
                m.global_queue_depth(),
            ));
            out.push(gauge(
                "tokio.runtime.blocking.in_flight",
                "{task}",
                super::otel::BLOCKING.load(Ordering::Relaxed).max(0) as usize,
            ));
            let busy: Duration = (0..m.num_workers())
                .map(|w| m.worker_total_busy_duration(w))
                .sum();
            {
                let mut before = previous_busy.guard();
                let delta = before.map_or(busy, |b| busy.saturating_sub(b));
                *before = Some(busy);
                out.push(sum_metric(
                    "tokio.runtime.workers.busy_time",
                    "s",
                    true,
                    false,
                    vec![number(previous, at, delta.as_secs_f64(), &[])],
                ));
            }
        }
        out
    });
}

pub fn cpu_time() -> Option<Duration> {
    let mut usage = std::mem::MaybeUninit::<libc::rusage>::zeroed();
    // SAFETY: getrusage fills the struct it is handed.
    if unsafe { libc::getrusage(libc::RUSAGE_SELF, usage.as_mut_ptr()) } != 0 {
        return None;
    }
    // SAFETY: initialized by the successful call above.
    let u = unsafe { usage.assume_init() };
    let time = |t: libc::timeval| Duration::new(t.tv_sec as u64, t.tv_usec as u32 * 1000);
    Some(time(u.ru_utime) + time(u.ru_stime))
}
pub fn rss_bytes() -> Option<u64> {
    let statm = std::fs::read_to_string("/proc/self/statm").ok()?;
    let pages: u64 = statm.split_whitespace().nth(1)?.parse().ok()?;
    // SAFETY: sysconf has no preconditions.
    let page = unsafe { libc::sysconf(libc::_SC_PAGESIZE) };
    Some(pages * u64::try_from(page).ok()?)
}
