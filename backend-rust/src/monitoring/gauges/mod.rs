//! What the server is up to, reported every ten seconds, and every thirty where that is often enough.

#[cfg(feature = "pgch")]
mod clickhouse;

use std::{
    collections::HashMap,
    sync::Arc,
    thread,
    time::{Duration, Instant},
};

use serde_json::Value;

use super::{
    enabled, ingest,
    metrics::{gauge, gauge_of},
    pool::MAIN_POOL,
    runtime,
};
use crate::{app::App, controllers::overview, symbols, unwind};

const INTERVAL: Duration = Duration::from_secs(10);

/// Reports until the server is gone.
pub fn start(app: &Arc<App>) {
    if !enabled() {
        return;
    }
    let app = Arc::downgrade(app);
    thread::spawn(move || {
        let mut gauges = Gauges::default();
        for tick in 0u64.. {
            let Some(app) = app.upgrade() else { break };
            unwind::tick(|| gauges.report(&app, tick));
            drop(app);
            thread::sleep(INTERVAL);
        }
    });
}

#[derive(Default)]
struct Gauges {
    totals: Totals,
    cpu: Option<(Duration, Instant)>,
    /// When the last reported pass over the SLOs was.
    slo_tick: Option<String>,
    #[cfg(feature = "pgch")]
    clickhouse: clickhouse::Replicas,
}

/// The totals of the last report. What is reported is how much each has grown since.
#[derive(Default)]
struct Totals(HashMap<String, u64>);

impl Totals {
    /// None the first time. A total that shrank has started over.
    fn growth(&mut self, name: &str, total: u64) -> Option<u64> {
        let before = self.0.insert(name.into(), total)?;
        Some(total.checked_sub(before).unwrap_or(total))
    }

    fn report(&mut self, name: &str, total: u64) {
        if let Some(grown) = self.growth(name, total) {
            gauge(name, grown as f64);
        }
    }
}

fn float(value: &Value) -> f64 {
    value.as_f64().unwrap_or_default()
}

fn whole(value: &Value) -> u64 {
    value.as_u64().unwrap_or_default()
}

/// Reports members of a section of the health report under other names.
fn gauges(section: &Value, names: &[(&str, &str)]) {
    for (name, member) in names {
        gauge(name, float(&section[member]));
    }
}

impl Gauges {
    fn report(&mut self, app: &App, tick: u64) {
        #[cfg(feature = "pgch")]
        if tick.is_multiple_of(6) {
            self.clickhouse.report(app);
        }
        let Ok(health) = overview::health_snapshot(app) else {
            return;
        };
        self.outbox(&health["outbox"]);
        self.synthetics(&health["synthetics"]);
        self.recordings(app);
        self.client_metrics(&health["clientMetrics"]);
        #[cfg(feature = "duckdb")]
        self.duckdb(&health);
        if tick.is_multiple_of(3) {
            ingest::report();
            self.totals.report(
                "traceway.ingest.admission_rejected.delta",
                whole(&health["ingestRejected"]),
            );
            self.totals.report(
                "traceway.storage.rows_dropped.delta",
                whole(&health["droppedRowsTotal"]),
            );
            self.source_maps();
            self.process();
            self.pools(app);
            self.slos(&health["slo"]);
        }
    }

    fn totals(&mut self, section: &Value, names: &[(&str, &str)]) {
        for (name, member) in names {
            self.totals.report(name, whole(&section[member]));
        }
    }

    fn outbox(&mut self, outbox: &Value) {
        gauges(
            outbox,
            &[
                ("traceway.outbox.pending", "pending"),
                ("traceway.outbox.sending", "sending"),
                ("traceway.outbox.oldest_pending_sec", "oldestPendingAgeSec"),
                ("traceway.outbox.failed_rows", "failedRows"),
            ],
        );
        self.totals(
            outbox,
            &[
                ("traceway.outbox.sent.delta", "sentTotal"),
                (
                    "traceway.outbox.terminal_failures.delta",
                    "terminalFailuresTotal",
                ),
            ],
        );
    }

    fn synthetics(&mut self, synthetics: &Value) {
        gauges(
            synthetics,
            &[
                ("traceway.synthetics.queued", "queuedRuns"),
                ("traceway.synthetics.claimed", "claimedRuns"),
                (
                    "traceway.synthetics.oldest_queued_sec",
                    "oldestQueuedAgeSec",
                ),
                ("traceway.synthetics.checks_down", "checksDown"),
                ("traceway.synthetics.runners_online", "runnersOnline"),
            ],
        );
        self.totals(
            synthetics,
            &[
                ("traceway.synthetics.executed.delta", "executedTotal"),
                ("traceway.synthetics.missed.delta", "missedTotal"),
            ],
        );
    }

    fn recordings(&mut self, app: &App) {
        let stats = app.recordings.stats();
        gauge("traceway.recordings.queue_depth", stats.waiting as f64);
        gauge("traceway.recordings.in_flight", stats.in_flight as f64);
        let totals = &mut self.totals;
        totals.report("traceway.recordings.uploaded.delta", stats.uploaded);
        totals.report("traceway.recordings.dropped.delta", stats.dropped);
        totals.report("traceway.recordings.failed.delta", stats.failed);
    }

    fn client_metrics(&mut self, client: &Value) {
        gauges(
            client,
            &[
                ("traceway.client_metrics.cells", "cells"),
                ("traceway.client_metrics.flush_ms", "lastFlushMs"),
                ("traceway.client_metrics.flush_rows", "lastFlushRows"),
            ],
        );
        self.totals(
            client,
            &[
                ("traceway.client_metrics.requests.delta", "requests"),
                ("traceway.client_metrics.observations.delta", "observations"),
                (
                    "traceway.client_metrics.folded_dimensions.delta",
                    "foldedDimensions",
                ),
            ],
        );
        for (reason, total) in client["dropped"].as_object().into_iter().flatten() {
            let key = format!("client_metrics.dropped.{reason}");
            if let Some(grown @ 1..) = self.totals.growth(&key, whole(total)) {
                gauge_of(
                    "traceway.client_metrics.dropped.delta",
                    grown as f64,
                    &[("reason", reason)],
                );
            }
        }
    }

    #[cfg(feature = "duckdb")]
    fn duckdb(&mut self, health: &Value) {
        let engine = &health["engine"];
        for (name, member) in [
            ("traceway.duckdb.db_size_mb", "dbSizeBytes"),
            ("traceway.duckdb.wal_size_mb", "walSizeBytes"),
            ("traceway.duckdb.memory_used_mb", "memoryUsedBytes"),
        ] {
            gauge(name, float(&engine[member]) / 1024. / 1024.);
        }
        gauges(
            engine,
            &[("traceway.duckdb.read_pool.in_use", "readPoolInUse")],
        );
        self.totals(
            health,
            &[
                ("traceway.duckdb.rows_dropped.delta", "droppedRowsTotal"),
                ("traceway.duckdb.insert_failures.delta", "insertFailures"),
            ],
        );
        self.totals(
            engine,
            &[
                (
                    "traceway.duckdb.read_pool.wait_count.delta",
                    "readPoolWaitCount",
                ),
                ("traceway.duckdb.read_pool.wait_ms.delta", "readPoolWaitMs"),
            ],
        );
    }

    fn source_maps(&mut self) {
        let maps = symbols::stats();
        gauge("traceway.sourcemap.entries", maps.entries as f64);
        gauge("traceway.sourcemap.bytes", maps.bytes as f64);
        gauge("traceway.sourcemap.negative_entries", maps.refused as f64);
        gauge("traceway.sourcemap.parse_ms", maps.parse_ms);
        let counts = maps.counts;
        for (name, total) in [
            ("traceway.sourcemap.hits.delta", counts.hits),
            ("traceway.sourcemap.misses.delta", counts.misses),
            ("traceway.sourcemap.evictions.delta", counts.evictions),
            ("traceway.sourcemap.load_failures.delta", counts.failures),
            ("traceway.sourcemap.not_found.delta", counts.not_found),
            (
                "traceway.sourcemap.negative_hits.delta",
                counts.negative_hits,
            ),
            ("traceway.sourcemap.store_hits.delta", counts.store_hits),
            ("traceway.sourcemap.builds.delta", counts.builds),
        ] {
            self.totals.report(name, total);
        }
    }

    fn process(&mut self) {
        if let Some(bytes) = runtime::rss_bytes() {
            gauge("traceway.proc.rss_mb", bytes as f64 / 1024. / 1024.);
        }
        let Some(used) = runtime::cpu_time() else {
            return;
        };
        let now = Instant::now();
        if let Some((before, at)) = self.cpu.replace((used, now)) {
            // Follows the CPU limit of a container.
            let cores = thread::available_parallelism().map_or(1, usize::from) as f64;
            let share = used.saturating_sub(before).as_secs_f64() / (now - at).as_secs_f64();
            gauge("traceway.proc.cpu_pcnt", share / cores * 100.);
        }
    }

    #[cfg(not(feature = "pgch"))]
    fn pools(&mut self, app: &App) {
        let (in_use, waits, wait_ms) = MAIN_POOL.stats(&app.main);
        self.pool(PoolUse {
            name: "main",
            max: 1,
            open: 1,
            in_use,
            waits,
            wait_ms,
        });
        let writer = super::pool::TELEMETRY_POOL.stats(&app.telemetry);
        let views = app.views.stats();
        self.pool(PoolUse {
            name: "telemetry",
            max: 1 + crate::db::views::READERS as u64,
            open: 1 + views.open as u64,
            in_use: writer.0 + views.in_use as u64,
            waits: writer.1 + views.waits,
            wait_ms: writer.2 + views.waited.as_millis() as u64,
        });
    }

    #[cfg(feature = "pgch")]
    fn pools(&mut self, app: &App) {
        use crate::db::remote::{LOOKUPS, Lease, READERS};

        gauge("traceway.ch.pool.in_use", Lease::in_use() as f64);
        let (in_use, waits, wait_ms) = MAIN_POOL.stats(&app.main);
        let mut main = PoolUse {
            name: "main",
            max: 1 + (READERS + LOOKUPS) as u64,
            open: 1,
            in_use,
            waits,
            wait_ms,
        };
        for pool in [&app.readers, &app.lookups] {
            let pool = pool.stats();
            main.open += pool.open as u64;
            main.in_use += pool.in_use as u64;
            main.waits += pool.waits;
            main.wait_ms += pool.waited.as_millis() as u64;
        }
        self.pool(main);
    }

    fn pool(&mut self, pool: PoolUse) {
        let tags = [("pool", pool.name)];
        for (name, value) in [
            ("traceway.db.pool.open", pool.open),
            ("traceway.db.pool.in_use", pool.in_use),
            (
                "traceway.db.pool.idle",
                pool.open.saturating_sub(pool.in_use),
            ),
            ("traceway.db.pool.max_open", pool.max),
        ] {
            gauge_of(name, value as f64, &tags);
        }
        for (name, total) in [
            ("traceway.db.pool.wait_count.delta", pool.waits),
            ("traceway.db.pool.wait_ms.delta", pool.wait_ms),
        ] {
            let key = format!("{name}.{}", pool.name);
            if let Some(grown) = self.totals.growth(&key, total) {
                gauge_of(name, grown as f64, &tags);
            }
        }
    }

    fn slos(&mut self, slo: &Value) {
        gauges(
            &slo["freshness"],
            &[
                ("traceway.slo.enabled", "enabled"),
                ("traceway.slo.stale", "stale"),
                ("traceway.slo.max_staleness_sec", "maxStalenessSec"),
                ("traceway.slo.backfill_pending", "backfillPending"),
            ],
        );
        gauges(
            slo,
            &[
                ("traceway.slo.tick.running_sec", "runningForSec"),
                ("traceway.slo.shards_owned", "ownedShards"),
                ("traceway.slo.instances", "instances"),
            ],
        );
        self.totals(
            slo,
            &[
                ("traceway.slo.computed.delta", "computedTotal"),
                ("traceway.slo.errors.delta", "errorsTotal"),
                ("traceway.slo.timeouts.delta", "timeoutsTotal"),
            ],
        );
        let last = &slo["lastTick"];
        let at = last["at"].as_str();
        if at.is_none() || at == self.slo_tick.as_deref() {
            return;
        }
        self.slo_tick = at.map(str::to_owned);
        gauges(
            last,
            &[
                ("traceway.slo.tick.duration_ms", "durationMs"),
                ("traceway.slo.tick.compute_ms", "computeMs"),
                ("traceway.slo.tick.store_ms", "storeMs"),
                ("traceway.slo.tick.snapshot_ms", "snapshotMs"),
                ("traceway.slo.tick.slos", "slos"),
                ("traceway.slo.tick.buckets", "buckets"),
                ("traceway.slo.tick.full_snapshots", "fullSnapshots"),
            ],
        );
        let slowest = &last["slowest"];
        if let Some(kind) = slowest["kind"].as_str() {
            let took = float(&slowest["durationMs"]);
            gauge_of("traceway.slo.tick.slowest_ms", took, &[("kind", kind)]);
        }
    }
}

/// The connections to a database.
struct PoolUse {
    name: &'static str,
    max: u64,
    open: u64,
    in_use: u64,
    waits: u64,
    wait_ms: u64,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn growth_starts_at_the_second_report_and_survives_a_reset() {
        let mut totals = Totals::default();
        assert_eq!(totals.growth("x", 5), None);
        assert_eq!(totals.growth("x", 8), Some(3));
        assert_eq!(totals.growth("x", 2), Some(2));
    }
}
