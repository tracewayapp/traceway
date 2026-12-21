//! METRIC_ROLLUP_REPAIR: merges the ClickHouse rollup rows that unsorted tag maps split into several
//! series, a partition at a time, as Go's `clickhouse/metric_rollup_repair.go` does (see
//! dev-docs/telemetry-internals.md). Every step can be repeated: the staging table's name is the only
//! state, and the pass runs under the PostgreSQL advisory lock Go uses, so the two never overlap.
use super::{Connection, clickhouse::Store};
use rusqlite::types::Value;
use std::{
    collections::BTreeMap,
    sync::Arc,
    time::{Duration, Instant},
};

const STAGED: &str = "_tagrepair_";
const BUILD: &str = "_tagbuild";
const UNSORTED: &str = "tags != mapSort(tags)";
const ON_DAY: &str = "toDate(recorded_at) = toDate(?)";
const CONSISTENT: &str = " SETTINGS select_sequential_consistency = 1";
const MOVE_TRIES: u32 = 5;
const SPACE_FACTOR: i64 = 2;
const DELETE_RETRIES: u32 = 3;
const FAILED_POLLS: u32 = 30;
const MAX_POLL: Duration = Duration::from_secs(2);
const PROGRESS_EVERY: Duration = Duration::from_secs(30);
const STALL: Duration = Duration::from_secs(30 * 60);
const INTERVAL: Duration = Duration::from_secs(3600);
const LOCK: i64 = 824737009;
const DIMENSIONS: &str = "release, env, os, os_major, client, client_major, form_factor, device_class, network, country, view";

type Outcome<T = ()> = anyhow::Result<T>;

struct Table {
    name: &'static str,
    view: &'static str,
    keys: String,
    columns: &'static str,
    merged: &'static str,
}

fn tables() -> Vec<Table> {
    let point = |name, view| Table {
        name,
        view,
        keys: "project_id, name, recorded_at".into(),
        columns: "min_val, max_val, sum_val, count_val",
        merged: "minMergeState(min_val), maxMergeState(max_val), sumMergeState(sum_val), countMergeState(count_val)",
    };
    let histogram = |name, view| Table {
        name,
        view,
        keys: format!("project_id, name, recorded_at, {DIMENSIONS}"),
        columns: "cnt, total, min_val, max_val, zero_cnt, buckets, weight_squares",
        merged: "sum(cnt), sum(total), min(min_val), max(max_val), sum(zero_cnt), sumMap(buckets.1, buckets.2), sum(if(weight_squares > 0, weight_squares, cnt * 1000))",
    };
    vec![
        point("metric_points_1h", "metric_points_1h_mv"),
        point("metric_points_1d", "metric_points_1d_mv"),
        histogram("metric_histograms_1h", "metric_histograms_1h_mv"),
        histogram("metric_histograms_1d", "metric_histograms_1d_mv"),
    ]
}

struct Work<'a> {
    table: &'a Table,
    partition: String,
    // Days of the last year with unsorted rows, oldest first.
    days: Vec<(String, i64)>,
    rows: i64,
    staged: String,
    since: String,
}

#[derive(Default)]
pub struct Report {
    pub partitions: u64,
    pub skipped: Vec<String>,
    pub rows_before: i64,
    pub rows_after: i64,
}

// `metric rollup repair: <event> key=value ...`, the line Go writes.
// The pairs are also rollup_repair.* attributes of the exported record (Go's LogEvent).
fn log(severity: &str, event: &str, pairs: &[(&str, String)]) {
    let mut line = format!("{severity}metric rollup repair: {event}");
    let mut fields = vec![("rollup_repair.event".to_owned(), event.to_owned())];
    for (key, value) in pairs {
        fields.push((format!("rollup_repair.{key}"), value.clone()));
        if value.contains([' ', '\t', '\n', '"']) {
            line += &format!(" {key}={value:?}");
        } else {
            line += &format!(" {key}={value}");
        }
    }
    let fields: Vec<(&str, &str)> = fields
        .iter()
        .map(|(k, v)| (k.as_str(), v.as_str()))
        .collect();
    crate::monitoring::log_fields(&line, &fields);
}

fn days_back(today: chrono::NaiveDate, first: chrono::NaiveDate) -> Vec<String> {
    let mut days = vec![];
    let mut day = today;
    while day >= first {
        days.push(day.format("%Y-%m-%d").to_string());
        day -= chrono::Duration::days(1);
    }
    days
}
fn staged_name(table: &str, partition: &str, since: &str) -> String {
    format!("{table}{STAGED}{partition}_{}", since.replace('-', ""))
}
fn staged_parts(table: &str, name: &str) -> Outcome<(String, String)> {
    let suffix = name
        .strip_prefix(&format!("{table}{STAGED}"))
        .unwrap_or(name);
    if let Some((partition, day)) = suffix.rsplit_once('_')
        && !partition.is_empty()
        && let Ok(day) = chrono::NaiveDate::parse_from_str(day, "%Y%m%d")
    {
        return Ok((partition.into(), day.format("%Y-%m-%d").to_string()));
    }
    anyhow::bail!("staging table {name} is not named <partition>_<first day>")
}
fn valid_partition(p: &str) -> bool {
    !p.is_empty()
        && p.bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
}

struct Pass<'a> {
    ch: &'a Store,
    guard: &'a dyn Fn(&str) -> Outcome,
    today: chrono::NaiveDate,
    report: Report,
}

impl Pass<'_> {
    fn count(&self, sql: &str, args: Vec<Value>) -> Outcome<i64> {
        let rows = self.ch.query(sql, args)?;
        Ok(rows
            .first()
            .map(|r| r.get::<_, i64>(0))
            .transpose()?
            .unwrap_or(0))
    }
    fn text(s: &str) -> Value {
        Value::Text(s.into())
    }

    fn require_sorted_view(&self, t: &Table) -> Outcome {
        let sorted = self.count(
            "SELECT count() FROM system.tables WHERE database = currentDatabase() AND name = ? AND position(as_select, 'mapSort(') > 0",
            vec![Self::text(t.view)],
        ).map_err(|e| anyhow::anyhow!("{}: reading the view: {e}", t.view))?;
        anyhow::ensure!(
            sorted > 0,
            "{} does not sort tags, so rows of {} cannot be merged safely",
            t.view,
            t.name
        );
        Ok(())
    }

    fn scan<'t>(&self, t: &'t Table) -> Outcome<Vec<Work<'t>>> {
        let mut found: BTreeMap<String, Work<'t>> = BTreeMap::new();
        let mut order = vec![];
        let mut item = |found: &mut BTreeMap<String, Work<'t>>, partition: &str| {
            if !found.contains_key(partition) {
                order.push(partition.to_string());
                found.insert(
                    partition.into(),
                    Work {
                        table: t,
                        partition: partition.into(),
                        days: vec![],
                        rows: 0,
                        staged: String::new(),
                        since: String::new(),
                    },
                );
            }
        };
        for row in self.ch.query(
            "SELECT name FROM system.tables WHERE database = currentDatabase() AND startsWith(name, ?) ORDER BY name",
            vec![Self::text(&format!("{}{STAGED}", t.name))],
        )? {
            let name: String = row.get(0)?;
            let (partition, since) = staged_parts(t.name, &name)?;
            item(&mut found, &partition);
            let work = found.get_mut(&partition).unwrap();
            anyhow::ensure!(
                work.staged.is_empty(),
                "partition {partition} is staged twice, in {} and {name}",
                work.staged
            );
            work.staged = name;
            work.since = since;
        }
        let days = days_back(
            self.today,
            self.today
                .checked_sub_months(chrono::Months::new(12))
                .unwrap_or(self.today),
        );
        let query = format!(
            "SELECT _partition_id, count() FROM {} WHERE {ON_DAY} AND {UNSORTED} GROUP BY _partition_id ORDER BY _partition_id DESC",
            t.name
        );
        let (mut total, mut last_log) = (0, Instant::now());
        for (index, day) in days.iter().enumerate() {
            for row in self
                .ch
                .query(&query, vec![Self::text(day)])
                .map_err(|e| anyhow::anyhow!("{day}: {e}"))?
            {
                let partition: String = row.get(0)?;
                let count: i64 = row.get(1)?;
                item(&mut found, &partition);
                let work = found.get_mut(&partition).unwrap();
                work.days.push((day.clone(), count));
                work.rows += count;
                total += count;
            }
            if last_log.elapsed() >= PROGRESS_EVERY {
                last_log = Instant::now();
                log(
                    "",
                    "scan_running",
                    &[
                        ("table", t.name.into()),
                        ("day", day.clone()),
                        ("position", format!("{}/{}", index + 1, days.len())),
                        ("rows", total.to_string()),
                    ],
                );
            }
        }
        Ok(order
            .into_iter()
            .filter_map(|p| found.remove(&p))
            .map(|mut w| {
                w.days.sort();
                w
            })
            .collect())
    }

    fn lacks_space(&self, t: &Table, partition: &str) -> Outcome<Option<String>> {
        for row in self.ch.query(
            "SELECT parts.disk_name, max(parts.bytes_on_disk), any(disks.unreserved_space) FROM system.parts AS parts \
             INNER JOIN system.disks AS disks ON disks.name = parts.disk_name \
             WHERE parts.database = currentDatabase() AND parts.table = ? AND parts.partition_id = ? AND parts.active GROUP BY parts.disk_name",
            vec![Self::text(t.name), Self::text(partition)],
        )? {
            let disk: String = row.get(0)?;
            let largest: i64 = row.get(1)?;
            // Object storage reports free space beyond i64, which arrives as a float.
            let free = row.get::<_, i64>(2).or_else(|_| row.get::<_, f64>(2).map(|f| f as i64))?;
            let needed = largest.saturating_mul(SPACE_FACTOR);
            if free < needed {
                return Ok(Some(format!(
                    "disk {disk} has {} MB free, rewriting its parts needs about {} MB",
                    free >> 20,
                    needed >> 20
                )));
            }
        }
        Ok(None)
    }

    fn stage(&self, w: &Work, staged: &str) -> Outcome<i64> {
        let t = w.table;
        let build = format!("{}{BUILD}", t.name);
        self.ch
            .command(&format!("DROP TABLE IF EXISTS {build} SYNC"))?;
        self.ch
            .command(&format!("CREATE TABLE {build} AS {}", t.name))?;
        // A day at a time bounds the GROUP BY; a rollup bucket never spans two days.
        let insert = format!(
            "INSERT INTO {build} ({keys}, tags, {columns}) SELECT {keys}, mapSort(tags) AS sorted_tags, {merged} FROM {name} \
             WHERE _partition_id = ? AND {ON_DAY} AND {UNSORTED} GROUP BY {keys}, sorted_tags \
             SETTINGS max_execution_time = 0, max_bytes_before_external_group_by = 536870912",
            keys = t.keys,
            columns = t.columns,
            merged = t.merged,
            name = t.name
        );
        let mut after = 0;
        for (index, (day, rows)) in w.days.iter().enumerate() {
            (self.guard)("stage")?;
            let started = Instant::now();
            self.ch
                .query_command(&insert, vec![Self::text(&w.partition), Self::text(day)])
                .map_err(|e| anyhow::anyhow!("merging {day}: {e}"))?;
            let written =
                self.count(&format!("SELECT count() FROM {build}{CONSISTENT}"), vec![])?;
            log(
                "",
                "batch_merged",
                &[
                    ("table", t.name.into()),
                    ("partition", w.partition.clone()),
                    ("batch", day.clone()),
                    ("position", format!("{}/{}", index + 1, w.days.len())),
                    ("rows_in", rows.to_string()),
                    ("rows_out", (written - after).to_string()),
                    ("took_ms", started.elapsed().as_millis().to_string()),
                ],
            );
            after = written;
        }
        (self.guard)("publish")?;
        self.ch
            .command(&format!("RENAME TABLE {build} TO {staged}"))?;
        Ok(after)
    }

    // Returns once the staging table is empty, moving again while it is not; a repeated move adds nothing.
    fn move_staged(&self, t: &Table, staged: &str, partition: &str) -> Outcome {
        for attempt in 1.. {
            self.ch
                .command(&format!(
                    "ALTER TABLE {staged} MOVE PARTITION ID '{partition}' TO TABLE {}",
                    t.name
                ))
                .map_err(|e| anyhow::anyhow!("moving the merged rows in: {e}"))?;
            let left = self.count(&format!("SELECT count() FROM {staged}{CONSISTENT}"), vec![])?;
            if left == 0 {
                return Ok(());
            }
            anyhow::ensure!(
                attempt < MOVE_TRIES,
                "{left} merged rows are still in {staged} after {attempt} moves, the table is kept"
            );
            std::thread::sleep(MAX_POLL);
        }
        Ok(())
    }

    // The delete runs as a polled background mutation; the count of unsorted rows left decides.
    fn delete_unsorted(&self, t: &Table, partition: &str, since: &str, days: &[String]) -> Outcome {
        let command = format!(
            "DELETE IN PARTITION ID '{partition}' WHERE {UNSORTED} AND toDate(recorded_at) >= toDate('{since}')"
        );
        let mine = "database = currentDatabase() AND table = ? AND position(command, ?) > 0 AND position(command, 'mapSort(tags)') > 0";
        let marker = format!("IN PARTITION ID '{partition}'");
        let args = || vec![Self::text(t.name), Self::text(&marker)];
        let kill = || {
            let _ = self
                .ch
                .query_command(&format!("KILL MUTATION WHERE {mine}"), args());
        };
        let unsorted = || -> Outcome<i64> {
            let mut left = 0;
            for day in days {
                left += self.count(
                    &format!(
                        "SELECT count() FROM {} WHERE _partition_id = ? AND {ON_DAY} AND {UNSORTED}{CONSISTENT}",
                        t.name
                    ),
                    vec![Self::text(partition), Self::text(day)],
                )?;
            }
            Ok(left)
        };
        let started = Instant::now();
        let (mut issued, mut failed) = (0, 0);
        let mut poll = Duration::from_millis(50);
        let (mut last_parts, mut last_progress, mut last_log) =
            (0i64, Instant::now(), Instant::now());
        loop {
            let rows = self.ch.query(
                &format!("SELECT countIf(NOT is_done), toInt64(sumIf(parts_to_do, NOT is_done)), anyIf(latest_fail_reason, NOT is_done AND latest_fail_reason != '') FROM system.mutations WHERE {mine}"),
                args(),
            )?;
            let row = rows
                .first()
                .ok_or_else(|| anyhow::anyhow!("no mutation status"))?;
            let running: i64 = row.get(0)?;
            let parts: i64 = row.get(1)?;
            let reason: String = row.get(2)?;
            if reason.is_empty() {
                failed = 0;
            } else {
                failed += 1;
                if failed > FAILED_POLLS {
                    kill();
                    anyhow::bail!("the mutation keeps failing: {reason}");
                }
            }
            if running == 0 {
                let left = unsorted()?;
                if left == 0 {
                    return Ok(());
                }
                issued += 1;
                anyhow::ensure!(
                    issued <= DELETE_RETRIES,
                    "{left} unsorted rows are left after {DELETE_RETRIES} deletes: something still writes them"
                );
                self.ch.command(&format!(
                    "ALTER TABLE {} {command} SETTINGS mutations_sync = 0",
                    t.name
                ))?;
                (last_parts, last_progress) = (0, Instant::now());
            } else {
                if parts != last_parts {
                    (last_parts, last_progress) = (parts, Instant::now());
                }
                if last_progress.elapsed() > STALL {
                    kill();
                    anyhow::bail!(
                        "the mutation made no progress for 30m0s with {parts} parts to do: check the free disk space"
                    );
                }
                if last_log.elapsed() >= PROGRESS_EVERY {
                    last_log = Instant::now();
                    log(
                        "",
                        "delete_running",
                        &[
                            ("table", t.name.into()),
                            ("partition", partition.into()),
                            ("parts_to_do", parts.to_string()),
                            ("elapsed_ms", started.elapsed().as_millis().to_string()),
                        ],
                    );
                }
            }
            std::thread::sleep(poll);
            poll = (poll * 2).min(MAX_POLL);
        }
    }

    fn repair(&mut self, w: &Work, index: usize, total: usize) -> Outcome {
        let t = w.table;
        let partition = w.partition.as_str();
        anyhow::ensure!(
            valid_partition(partition),
            "unexpected partition id {partition:?}"
        );
        let started = Instant::now();
        let position = format!("{index}/{total}");
        let (mut staged, mut since) = (w.staged.clone(), w.since.clone());
        let days: Vec<String>;
        let (mut before, mut after) = (0, 0);
        if staged.is_empty() {
            let Some((first, _)) = w.days.first() else {
                return Ok(());
            };
            if let Some(reason) = self.lacks_space(t, partition)? {
                self.report
                    .skipped
                    .push(format!("{} partition {partition}: {reason}", t.name));
                log(
                    "WARNING: ",
                    "partition_skipped",
                    &[
                        ("table", t.name.into()),
                        ("partition", partition.into()),
                        ("position", position),
                        ("reason", reason),
                    ],
                );
                return Ok(());
            }
            since = first.clone();
            staged = staged_name(t.name, partition, &since);
            days = w.days.iter().map(|(d, _)| d.clone()).collect();
            after = self.stage(w, &staged)?;
            before = w.rows;
            self.report.rows_before += before;
            self.report.rows_after += after;
        } else {
            let first = chrono::NaiveDate::parse_from_str(&since, "%Y-%m-%d")?;
            days = days_back(self.today, first);
            log(
                "",
                "partition_resumed",
                &[
                    ("table", t.name.into()),
                    ("partition", partition.into()),
                    ("position", position.clone()),
                    ("since", since.clone()),
                ],
            );
        }
        let staged_at = started.elapsed();
        (self.guard)("move")?;
        self.move_staged(t, &staged, partition)?;
        let moved_at = started.elapsed();
        (self.guard)("delete")?;
        self.delete_unsorted(t, partition, &since, &days)
            .map_err(|e| anyhow::anyhow!("deleting the unsorted rows: {e}"))?;
        let deleted_at = started.elapsed();
        (self.guard)("drop")?;
        // Once more, now that the delete has given every replica time to see the copies.
        self.move_staged(t, &staged, partition)?;
        self.ch
            .command(&format!("DROP TABLE IF EXISTS {staged} SYNC"))?;
        self.report.partitions += 1;
        log(
            "",
            "partition_done",
            &[
                ("table", t.name.into()),
                ("partition", partition.into()),
                ("position", position),
                ("rows_in", before.to_string()),
                ("rows_out", after.to_string()),
                ("stage_ms", staged_at.as_millis().to_string()),
                ("move_ms", (moved_at - staged_at).as_millis().to_string()),
                ("delete_ms", (deleted_at - moved_at).as_millis().to_string()),
                ("took_ms", started.elapsed().as_millis().to_string()),
            ],
        );
        Ok(())
    }
}

/// One pass. `guard` is asked before every step that changes data and stops the pass with an error.
pub fn repair(ch: &Store, guard: &dyn Fn(&str) -> Outcome) -> Outcome<Report> {
    let started = Instant::now();
    let today: String = ch
        .query("SELECT toString(today())", vec![])?
        .first()
        .ok_or_else(|| anyhow::anyhow!("reading the server's date"))?
        .get(0)?;
    let mut pass = Pass {
        ch,
        guard,
        today: chrono::NaiveDate::parse_from_str(&today, "%Y-%m-%d")?,
        report: Report::default(),
    };
    let tables = tables();
    let result = (|| -> Outcome {
        let mut work = vec![];
        for t in &tables {
            pass.require_sorted_view(t)?;
            let began = Instant::now();
            let items = pass
                .scan(t)
                .map_err(|e| anyhow::anyhow!("{}: listing partitions: {e}", t.name))?;
            log(
                "",
                "table_scanned",
                &[
                    ("table", t.name.into()),
                    ("partitions", items.len().to_string()),
                    (
                        "rows",
                        items.iter().map(|w| w.rows).sum::<i64>().to_string(),
                    ),
                    ("took_ms", began.elapsed().as_millis().to_string()),
                ],
            );
            work.extend(items);
        }
        log(
            "",
            "pass_started",
            &[
                ("partitions", work.len().to_string()),
                ("rows", work.iter().map(|w| w.rows).sum::<i64>().to_string()),
            ],
        );
        let total = work.len();
        for (index, item) in work.iter().enumerate() {
            pass.repair(item, index + 1, total).map_err(|e| {
                anyhow::anyhow!("{} partition {}: {e}", item.table.name, item.partition)
            })?;
        }
        Ok(())
    })();
    let r = &pass.report;
    let mut summary = vec![
        ("partitions_done", r.partitions.to_string()),
        ("partitions_skipped", r.skipped.len().to_string()),
        ("rows_in", r.rows_before.to_string()),
        ("rows_out", r.rows_after.to_string()),
        ("took_ms", started.elapsed().as_millis().to_string()),
    ];
    if let Err(e) = result {
        summary.push(("error", e.to_string()));
        log("WARNING: ", "pass_failed", &summary);
        return Err(e);
    }
    log("", "pass_finished", &summary);
    Ok(pass.report)
}

fn locked(pg: &Connection) -> Outcome<bool> {
    let rows = match pg {
        Connection::Pg(pg) => pg.query(
            "SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND objid = ? AND pid = pg_backend_pid() AND granted",
            vec![Value::Integer(LOCK)],
        )?,
        Connection::Ch(_) => anyhow::bail!("the main database is not PostgreSQL"),
    };
    Ok(rows
        .first()
        .map(|r| r.get::<_, i64>(0))
        .transpose()?
        .unwrap_or(0)
        > 0)
}

// Ends for good after the first pass that leaves nothing behind.
fn run(app: &crate::App, task: &crate::monitoring::Task) -> Outcome<bool> {
    let ch = match &*app.store().map_err(|e| anyhow::anyhow!("{}", e.1))? {
        Connection::Ch(ch) => ch.writer(),
        Connection::Pg(_) => anyhow::bail!("telemetry is not ClickHouse"),
    };
    let held = {
        let db = app.db().map_err(|e| anyhow::anyhow!("{}", e.1))?;
        let Connection::Pg(pg) = &*db else {
            anyhow::bail!("the main database is not PostgreSQL")
        };
        pg.query("SELECT pg_try_advisory_lock(?)", vec![Value::Integer(LOCK)])?
            .first()
            .map(|r| r.get::<_, bool>(0))
            .transpose()?
            .unwrap_or(false)
    };
    if !held {
        crate::monitoring::log(
            "metric rollup repair: another instance is running it, checking again in 1h0m0s",
        );
        task.skip();
        return Ok(false);
    }
    // The lock lives on the shared main-DB session; a reconnect loses it, which the guard notices.
    let guard = |step: &str| -> Outcome {
        let db = app.db().map_err(|e| anyhow::anyhow!("{}", e.1))?;
        anyhow::ensure!(
            locked(&db).unwrap_or(false),
            "lost the repair lock before {step}"
        );
        Ok(())
    };
    let result = repair(&ch, &guard);
    if let Ok(db) = app.db()
        && let Connection::Pg(pg) = &*db
    {
        let _ = pg.query("SELECT pg_advisory_unlock(?)", vec![Value::Integer(LOCK)]);
    }
    match result {
        Err(e) => {
            crate::monitoring::log(&format!(
                "WARNING: metric rollup repair: stopped, retrying in 1h0m0s: {e}"
            ));
            crate::monitoring::capture_ctx(format!("metric rollup repair stopped: {e}"));
            Ok(false)
        }
        Ok(report) if !report.skipped.is_empty() => {
            crate::monitoring::log(&format!(
                "WARNING: metric rollup repair: {} partitions were skipped, retrying in 1h0m0s: {}",
                report.skipped.len(),
                report.skipped.join("; ")
            ));
            Ok(false)
        }
        Ok(_) => {
            crate::monitoring::log(
                "metric rollup repair: complete, METRIC_ROLLUP_REPAIR can be unset",
            );
            Ok(true)
        }
    }
}

pub fn start(app: &Arc<crate::App>) {
    let weak = Arc::downgrade(app);
    std::thread::spawn(move || {
        loop {
            let Some(app) = weak.upgrade() else { return };
            let finished = crate::unwind::tick(|| {
                crate::monitoring::task("retention.metric_rollup_repair", |t| {
                    run(&app, t).unwrap_or_else(|e| {
                        crate::monitoring::log(&format!(
                            "WARNING: metric rollup repair: could not take the lock, retrying in 1h0m0s: {e}"
                        ));
                        crate::monitoring::capture_ctx(format!(
                            "metric rollup repair: taking the lock: {e}"
                        ));
                        false
                    })
                })
            });
            if finished == Some(true) {
                return;
            }
            drop(app);
            std::thread::sleep(INTERVAL);
        }
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn staging_names() {
        let name = staged_name("metric_points_1h", "20260102", "2026-01-05");
        assert_eq!(name, "metric_points_1h_tagrepair_20260102_20260105");
        assert_eq!(
            staged_parts("metric_points_1h", &name).unwrap(),
            ("20260102".into(), "2026-01-05".into())
        );
        assert!(staged_parts("metric_points_1h", "metric_points_1h_tagrepair_x").is_err());
        assert!(valid_partition("2026_01-a"));
        assert!(!valid_partition("1' OR 1"));
        let today = chrono::NaiveDate::from_ymd_opt(2026, 3, 2).unwrap();
        assert_eq!(
            days_back(today, today - chrono::Duration::days(2)),
            ["2026-03-02", "2026-03-01", "2026-02-28"]
        );
    }
}
