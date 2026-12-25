//! How ClickHouse is doing, from its system tables.

use std::{
    collections::HashMap,
    time::{Duration, Instant},
};

use crate::{
    app::App,
    db::telemetry::{Connection, params_from_iter},
    monitoring::metrics::{gauge, gauge_of},
};

const TABLES: [&str; 14] = [
    "traces",
    "log_records",
    "metric_points",
    "metric_histograms",
    "spans_v2",
    "exceptions_v2",
    "endpoints_v2",
    "tasks_v2",
    "ai_traces_v2",
    "spans",
    "exception_stack_traces",
    "endpoints",
    "tasks",
    "ai_traces",
];

/// The totals of `system.events` that are reported as growth.
const EVENTS: [(&str, &str); 4] = [
    ("InsertedRows", "traceway.ch.inserted_rows.delta"),
    ("FailedInsertQuery", "traceway.ch.failed_inserts.delta"),
    ("DelayedInserts", "traceway.ch.delayed_inserts.delta"),
    ("RejectedInserts", "traceway.ch.rejected_inserts.delta"),
];
type Totals = [u64; EVENTS.len()];

/// The last totals of each replica, and when they were read: whichever answers counts only its own.
#[derive(Default)]
pub struct Replicas(HashMap<String, (Totals, Instant)>);

impl Replicas {
    pub fn report(&mut self, app: &App) {
        let Ok(Ok(db)) = app.store().map(|db| db.try_clone()) else {
            return;
        };
        parts(&db);
        queries(&db);
        self.events(&db);
        disks(&db);
        memory(&db);
    }

    fn events(&mut self, db: &Connection) {
        let sums = EVENTS
            .map(|(event, _)| format!("toString(sumIf(value, event = '{event}'))"))
            .join(", ");
        let sql = format!("SELECT hostName() AS host, {sums} FROM system.events GROUP BY host");
        let rows = read(db, &sql, &[]);
        let Some(row) = rows.first() else { return };
        let totals = std::array::from_fn(|i| number(row, i + 1).unwrap_or_default());
        if let Some(growth) = self.growth(&row[0], totals, Instant::now()) {
            for ((_, name), grown) in EVENTS.iter().zip(growth) {
                gauge(name, grown as f64);
            }
        }
    }

    fn growth(&mut self, host: &str, totals: Totals, now: Instant) -> Option<Totals> {
        const REMEMBERED: Duration = Duration::from_secs(3600);
        self.0
            .retain(|_, (_, read)| now.duration_since(*read) <= REMEMBERED);
        let (before, _) = self.0.insert(host.into(), (totals, now))?;
        // A total that shrank has started over.
        Some(std::array::from_fn(|i| {
            totals[i].checked_sub(before[i]).unwrap_or(totals[i])
        }))
    }
}

/// The rows of a query that selects text: JSON's numbers do not hold every UInt64.
fn read(db: &Connection, sql: &str, args: &[&str]) -> Vec<Vec<String>> {
    let rows = db.prepare(sql).and_then(|mut statement| {
        statement
            .query_map(params_from_iter(args), |row| {
                Ok((0..).map_while(|i| row.get(i).ok()).collect())
            })?
            .collect()
    });
    rows.unwrap_or_default()
}

fn number<T: std::str::FromStr>(row: &[String], column: usize) -> Option<T> {
    row.get(column)?.parse().ok()
}

/// The number that a query selects.
fn single(db: &Connection, sql: &str) -> Option<f64> {
    number(read(db, sql, &[]).first()?, 0)
}

fn parts(db: &Connection) {
    for table in TABLES {
        let sql = "SELECT toString(count()), toString(sum(rows)) FROM system.parts
            WHERE database = currentDatabase() AND table = ? AND active";
        let rows = read(db, sql, &[table]);
        let Some(row) = rows.first() else { continue };
        let tags = [("table", table)];
        for (column, name) in ["traceway.ch.parts.active", "traceway.ch.parts.rows"]
            .into_iter()
            .enumerate()
        {
            if let Some(value) = number(row, column) {
                gauge_of(name, value, &tags);
            }
        }
    }
    let sql = "SELECT table, toString(max(parts)) FROM (
            SELECT table, partition, count() AS parts FROM system.parts
            WHERE database = currentDatabase() AND active GROUP BY table, partition
        ) GROUP BY table";
    for row in read(db, sql, &[]) {
        if let Some(parts) = number(&row, 1) {
            let tags = [("table", row[0].as_str())];
            gauge_of("traceway.ch.parts.max_per_partition", parts, &tags);
        }
    }
    let sql = "SELECT toString(count()) FROM system.merges WHERE database = currentDatabase()";
    if let Some(merges) = single(db, sql) {
        gauge("traceway.ch.merges.running", merges);
    }
}

fn queries(db: &Connection) {
    let sql = r"SELECT if(match(query, '(?i)^\\s*insert'), 'insert', 'read') AS kind,
            toString(count()), toString(max(elapsed)), toString(sum(memory_usage))
        FROM system.processes
        WHERE current_database = currentDatabase() AND query_id != queryID() GROUP BY kind";
    let running = read(db, sql, &[]);
    for kind in ["insert", "read"] {
        let row = running.iter().find(|row| row[0] == kind);
        for (column, name) in [
            (1, "traceway.ch.queries.running"),
            (2, "traceway.ch.queries.longest_sec"),
            (3, "traceway.ch.queries.memory_bytes"),
        ] {
            let value = row.and_then(|row| number(row, column)).unwrap_or_default();
            gauge_of(name, value, &[("kind", kind)]);
        }
    }
}

fn disks(db: &Connection) {
    let sql = "SELECT hostName(), name, toString(free_space), toString(total_space)
        FROM system.disks";
    for row in read(db, sql, &[]) {
        let (Some(free), Some(total)) = (number::<u64>(&row, 2), number::<u64>(&row, 3)) else {
            continue;
        };
        if !has_capacity(&row[1], total) {
            continue;
        }
        let tags = [("disk", row[1].as_str()), ("replica", row[0].as_str())];
        let used = total.saturating_sub(free) as f64 / total as f64;
        gauge_of("traceway.ch.disk.free_bytes", free as f64, &tags);
        gauge_of("traceway.ch.disk.total_bytes", total as f64, &tags);
        gauge_of("traceway.ch.disk.used_pcnt", used * 100., &tags);
    }
}

/// Object storage reports the largest number as its size, and temporary disks come and go.
fn has_capacity(name: &str, total: u64) -> bool {
    total != 0 && total != u64::MAX && !name.starts_with("__tmp_internal_")
}

fn memory(db: &Connection) {
    let sql = "SELECT toString(sum(value)) FROM system.metrics WHERE metric = 'MemoryTracking'";
    if let Some(bytes) = single(db, sql) {
        gauge("traceway.ch.memory.tracking_bytes", bytes);
    }
    let sql = "SELECT toString(sum(value)) FROM system.asynchronous_metrics
        WHERE metric = 'OSMemoryAvailable'";
    if let Some(bytes) = single(db, sql).filter(|bytes| *bytes > 0.) {
        gauge("traceway.ch.memory.os_available_bytes", bytes);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn disks_without_a_capacity_are_not_reported() {
        assert!(has_capacity("default", 1 << 30));
        assert!(!has_capacity("default", 0));
        assert!(!has_capacity("s3", u64::MAX));
        assert!(!has_capacity("__tmp_internal_3240813429", 1));
    }

    #[test]
    fn totals_are_compared_per_replica() {
        let mut replicas = Replicas::default();
        let start = Instant::now();
        assert_eq!(replicas.growth("a", [10, 1, 0, 0], start), None);
        assert_eq!(replicas.growth("b", [500, 0, 0, 0], start), None);
        let grown = replicas.growth("a", [25, 1, 2, 0], start);
        assert_eq!(grown, Some([15, 0, 2, 0]));
        let restarted = replicas.growth("a", [5, 1, 2, 0], start);
        assert_eq!(restarted, Some([5, 0, 0, 0]));
        let later = start + Duration::from_secs(3601);
        assert_eq!(replicas.growth("b", [700, 0, 0, 0], later), None);
        assert_eq!(replicas.0.len(), 1);
    }
}
