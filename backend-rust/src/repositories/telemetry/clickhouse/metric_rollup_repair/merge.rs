//! Repairs one partition: merges its unsorted rows into a staging table, moves them in, and deletes the
//! rows they were made of.

use std::{
    thread,
    time::{Duration, Instant},
};

use anyhow::{Context, ensure};
use chrono::NaiveDate;

use super::{
    Event, Guard, Report, Store, count,
    delete::delete_unsorted,
    plan::{ON_DAY, Staged, Table, UNSORTED, Work, days_back},
    text,
};

/// Added to the name of a table for one that is not complete yet.
const BUILD: &str = "_tagbuild";
/// On a cluster, for a read that must see what another replica was just told to write.
pub const CONSISTENT: &str = " SETTINGS select_sequential_consistency = 1";
const MOVES: u32 = 5;
const MOVE_PAUSE: Duration = Duration::from_secs(2);
/// How many times the largest part of a partition has to fit on its disk.
const SPACE_FACTOR: i64 = 2;

pub struct Merge<'a> {
    pub clickhouse: &'a Store,
    pub guard: Guard<'a>,
    pub today: NaiveDate,
    pub work: &'a Work,
    /// Of this partition among all, for the log.
    pub position: String,
}

/// The merged rows of a partition, ready to be moved in.
struct Merged {
    staged: Staged,
    days: Vec<NaiveDate>,
    rows_before: i64,
    rows_after: i64,
}

impl Merge<'_> {
    pub fn run(&self, report: &mut Report) -> anyhow::Result<()> {
        ensure!(
            is_partition_id(self.partition()),
            "unexpected partition id {:?}",
            self.partition()
        );
        let started = Instant::now();
        let merged = match &self.work.staged {
            Some(staged) => self.resume(staged),
            None => {
                if let Some(reason) = self.lacks_space()? {
                    self.event("partition_skipped")
                        .with("position", &self.position)
                        .with("reason", &reason)
                        .warn();
                    report.skipped.push(format!(
                        "{} partition {}: {reason}",
                        self.table().name,
                        self.partition()
                    ));
                    return Ok(());
                }
                self.stage()?
            }
        };
        report.rows_before += merged.rows_before;
        report.rows_after += merged.rows_after;
        let staged_at = started.elapsed();

        (self.guard)("move")?;
        self.move_in(&merged.staged)?;
        let moved_at = started.elapsed();

        (self.guard)("delete")?;
        delete_unsorted(self, merged.staged.since, &merged.days)
            .context("deleting the unsorted rows")?;
        let deleted_at = started.elapsed();

        (self.guard)("drop")?;
        // Once more, now that the delete has given every replica time to see the copies.
        self.move_in(&merged.staged)?;
        self.clickhouse
            .command(&format!("DROP TABLE IF EXISTS {} SYNC", merged.staged.name))?;
        report.partitions += 1;
        self.event("partition_done")
            .with("position", &self.position)
            .with("rows_in", merged.rows_before)
            .with("rows_out", merged.rows_after)
            .with("stage_ms", staged_at.as_millis())
            .with("move_ms", (moved_at - staged_at).as_millis())
            .with("delete_ms", (deleted_at - moved_at).as_millis())
            .with("took_ms", started.elapsed().as_millis())
            .log();
        Ok(())
    }

    pub fn table(&self) -> &'static Table {
        self.work.table
    }

    pub fn partition(&self) -> &str {
        &self.work.partition
    }

    pub fn event(&self, name: &'static str) -> Event {
        Event::new(name)
            .with("table", self.table().name)
            .with("partition", self.partition())
    }

    /// Goes on with what an earlier pass has merged.
    fn resume(&self, staged: &Staged) -> Merged {
        self.event("partition_resumed")
            .with("position", &self.position)
            .with("since", staged.since)
            .log();
        Merged {
            staged: staged.clone(),
            days: days_back(self.today, staged.since),
            rows_before: 0,
            rows_after: 0,
        }
    }

    /// Why the disks of the partition cannot take its parts a second time, if they cannot.
    fn lacks_space(&self) -> anyhow::Result<Option<String>> {
        let rows = self.clickhouse.query(
            "SELECT parts.disk_name, max(parts.bytes_on_disk), any(disks.unreserved_space) FROM system.parts AS parts \
             INNER JOIN system.disks AS disks ON disks.name = parts.disk_name \
             WHERE parts.database = currentDatabase() AND parts.table = ? AND parts.partition_id = ? AND parts.active GROUP BY parts.disk_name",
            &[text(self.table().name), text(self.partition())],
        )?;
        for row in rows {
            let disk: String = row.get(0)?;
            let largest: i64 = row.get(1)?;
            // Object storage reports more free space than an integer holds, which arrives as a float.
            let free = row
                .get::<_, i64>(2)
                .or_else(|_| row.get::<_, f64>(2).map(|free| free as i64))?;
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

    /// Merges the unsorted rows into a table that gets its name once it is complete.
    fn stage(&self) -> anyhow::Result<Merged> {
        let name = self.table().name;
        let build = format!("{name}{BUILD}");
        // Without the lock the table may be the one another server is filling.
        (self.guard)("stage")?;
        self.clickhouse
            .command(&format!("DROP TABLE IF EXISTS {build} SYNC"))?;
        self.clickhouse
            .command(&format!("CREATE TABLE {build} AS {name}"))?;
        let days = &self.work.days;
        let mut total = 0;
        // A day at a time limits what is grouped at once. No row of a rollup spans two days.
        for (index, (day, rows)) in days.iter().enumerate() {
            (self.guard)("stage")?;
            let started = Instant::now();
            self.merge_day(&build, *day)
                .with_context(|| format!("merging {day}"))?;
            let written = self.rows(&build)?;
            self.event("batch_merged")
                .with("batch", day)
                .with("position", format!("{}/{}", index + 1, days.len()))
                .with("rows_in", rows)
                .with("rows_out", written - total)
                .with("took_ms", started.elapsed().as_millis())
                .log();
            total = written;
        }
        (self.guard)("publish")?;
        let (since, _) = days.first().context("no unsorted rows")?;
        let staged = Staged::new(name, self.partition(), *since);
        self.clickhouse
            .command(&format!("RENAME TABLE {build} TO {}", staged.name))?;
        Ok(Merged {
            staged,
            days: days.iter().map(|(day, _)| *day).collect(),
            rows_before: self.work.rows(),
            rows_after: total,
        })
    }

    fn merge_day(&self, build: &str, day: NaiveDate) -> rusqlite::Result<()> {
        let Table {
            name,
            keys,
            columns,
            merged,
            ..
        } = self.table();
        let sql = format!(
            "INSERT INTO {build} ({keys}, tags, {columns}) SELECT {keys}, mapSort(tags) AS sorted_tags, {merged} FROM {name} \
             WHERE _partition_id = ? AND {ON_DAY} AND {UNSORTED} GROUP BY {keys}, sorted_tags \
             SETTINGS max_execution_time = 0, max_bytes_before_external_group_by = 536870912"
        );
        self.clickhouse
            .command_with(&sql, &[text(self.partition()), text(day)])
    }

    /// Moves the merged rows in until none is left. Moving them again adds nothing.
    fn move_in(&self, staged: &Staged) -> anyhow::Result<()> {
        let Staged { name, .. } = staged;
        let sql = format!(
            "ALTER TABLE {name} MOVE PARTITION ID '{}' TO TABLE {}",
            self.partition(),
            self.table().name
        );
        let mut left = 0;
        for attempt in 0..MOVES {
            if attempt > 0 {
                thread::sleep(MOVE_PAUSE);
            }
            self.clickhouse
                .command(&sql)
                .context("moving the merged rows in")?;
            left = self.rows(name)?;
            if left == 0 {
                return Ok(());
            }
        }
        anyhow::bail!(
            "{left} merged rows are still in {name} after {MOVES} moves, the table is kept"
        );
    }

    fn rows(&self, table: &str) -> anyhow::Result<i64> {
        let sql = format!("SELECT count() FROM {table}{CONSISTENT}");
        count(self.clickhouse, &sql, &[])
    }
}

/// Partition ids become part of a statement.
fn is_partition_id(id: &str) -> bool {
    let is_plain = |byte: u8| byte.is_ascii_alphanumeric() || matches!(byte, b'_' | b'-');
    !id.is_empty() && id.bytes().all(is_plain)
}

#[cfg(test)]
mod tests {
    use super::is_partition_id;

    #[test]
    fn partition_ids_are_plain() {
        assert!(is_partition_id("2026_01-a"));
        assert!(!is_partition_id("1' OR 1"));
        assert!(!is_partition_id(""));
    }
}
