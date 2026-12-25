//! Deletes the unsorted rows of a partition. ClickHouse does that in the background, so its progress is
//! watched, and the rows that are left decide when it is done.

use std::{
    thread,
    time::{Duration, Instant},
};

use anyhow::{Context, bail, ensure};
use chrono::NaiveDate;
use rusqlite::types::Value;

use super::{
    count,
    merge::{CONSISTENT, Merge},
    plan::{ON_DAY, PROGRESS_EVERY, UNSORTED},
    text,
};

const DELETES: u32 = 3;
/// How often in a row a mutation may report a failure, which it retries itself.
const FAILURES: u32 = 30;
const FIRST_POLL: Duration = Duration::from_millis(50);
const LONGEST_POLL: Duration = Duration::from_secs(2);
const STALLED: Duration = Duration::from_secs(30 * 60);
/// The mutations of a deletion, given the table and a part of the command.
const MUTATIONS: &str = "database = currentDatabase() AND table = ? AND position(command, ?) > 0 AND position(command, 'mapSort(tags)') > 0";

pub fn delete_unsorted(merge: &Merge, since: NaiveDate, days: &[NaiveDate]) -> anyhow::Result<()> {
    let deletion = Deletion { merge, since, days };
    let started = Instant::now();
    let mut poll = FIRST_POLL;
    let mut deletes = 0;
    let mut watch = Watch::default();
    loop {
        let status = deletion.status()?;
        if status.running == 0 {
            let left = deletion.rows_left()?;
            if left == 0 {
                return Ok(());
            }
            ensure!(
                deletes < DELETES,
                "{left} unsorted rows are left after {DELETES} deletes: something still writes them"
            );
            deletes += 1;
            deletion.start()?;
            watch = Watch::default();
        } else if let Err(e) = watch.check(&status) {
            deletion.kill();
            return Err(e);
        } else if watch.reported.elapsed() >= PROGRESS_EVERY {
            watch.reported = Instant::now();
            merge
                .event("delete_running")
                .with("parts_to_do", status.parts)
                .with("elapsed_ms", started.elapsed().as_millis())
                .log();
        }
        thread::sleep(poll);
        poll = (poll * 2).min(LONGEST_POLL);
    }
}

struct Deletion<'a> {
    merge: &'a Merge<'a>,
    since: NaiveDate,
    days: &'a [NaiveDate],
}

/// The mutations of a deletion that are not done.
struct Status {
    running: i64,
    parts: i64,
    failure: String,
}

impl Deletion<'_> {
    fn in_partition(&self) -> String {
        format!("IN PARTITION ID '{}'", self.merge.partition())
    }

    fn mutations(&self) -> [Value; 2] {
        [text(self.merge.table().name), text(self.in_partition())]
    }

    fn start(&self) -> rusqlite::Result<()> {
        self.merge.clickhouse.command(&format!(
            "ALTER TABLE {} DELETE {} WHERE {UNSORTED} AND toDate(recorded_at) >= toDate('{}') SETTINGS mutations_sync = 0",
            self.merge.table().name,
            self.in_partition(),
            self.since
        ))
    }

    fn status(&self) -> anyhow::Result<Status> {
        let sql = format!(
            "SELECT countIf(NOT is_done), toInt64(sumIf(parts_to_do, NOT is_done)), anyIf(latest_fail_reason, NOT is_done AND latest_fail_reason != '') FROM system.mutations WHERE {MUTATIONS}"
        );
        let rows = self.merge.clickhouse.query(&sql, &self.mutations())?;
        let row = rows.first().context("no mutation status")?;
        Ok(Status {
            running: row.get(0)?,
            parts: row.get(1)?,
            failure: row.get(2)?,
        })
    }

    fn rows_left(&self) -> anyhow::Result<i64> {
        let sql = format!(
            "SELECT count() FROM {} WHERE _partition_id = ? AND {ON_DAY} AND {UNSORTED}{CONSISTENT}",
            self.merge.table().name
        );
        let partition = self.merge.partition();
        self.days
            .iter()
            .map(|day| count(self.merge.clickhouse, &sql, &[text(partition), text(day)]))
            .sum()
    }

    /// Stops a deletion that gets nowhere. The next pass starts it again.
    fn kill(&self) {
        let sql = format!("KILL MUTATION WHERE {MUTATIONS}");
        drop(self.merge.clickhouse.command_with(&sql, &self.mutations()));
    }
}

/// How a mutation has been getting on.
struct Watch {
    failures: u32,
    parts: i64,
    progressed: Instant,
    reported: Instant,
}

impl Default for Watch {
    fn default() -> Self {
        Self {
            failures: 0,
            parts: 0,
            progressed: Instant::now(),
            reported: Instant::now(),
        }
    }
}

impl Watch {
    /// Fails when there is no point in waiting any longer.
    fn check(&mut self, status: &Status) -> anyhow::Result<()> {
        if status.failure.is_empty() {
            self.failures = 0;
        } else {
            self.failures += 1;
        }
        if self.failures > FAILURES {
            bail!("the mutation keeps failing: {}", status.failure);
        }
        if status.parts != self.parts {
            self.parts = status.parts;
            self.progressed = Instant::now();
        }
        ensure!(
            self.progressed.elapsed() <= STALLED,
            "the mutation made no progress for 30m0s with {} parts to do: check the free disk space",
            status.parts
        );
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_mutation_may_fail_for_a_while() {
        let mut watch = Watch::default();
        let mut status = Status {
            running: 1,
            parts: 4,
            failure: "no space left".into(),
        };
        for _ in 0..FAILURES {
            watch.check(&status).unwrap();
        }
        assert!(watch.check(&status).is_err());
        status.failure.clear();
        watch.check(&status).unwrap();
        assert_eq!(watch.failures, 0);
    }
}
