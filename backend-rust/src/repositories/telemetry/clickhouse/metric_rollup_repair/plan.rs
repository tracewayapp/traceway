//! What there is to repair: the partitions with unsorted rows, and those an earlier pass left halfway.

use std::time::{Duration, Instant};

use anyhow::{Context, ensure};
use chrono::{Months, NaiveDate};

use super::{Event, Store, count, text};

pub const UNSORTED: &str = "tags != mapSort(tags)";
pub const ON_DAY: &str = "toDate(recorded_at) = toDate(?)";
pub const PROGRESS_EVERY: Duration = Duration::from_secs(30);

/// Between the name of a table and what its staging table holds.
const STAGED: &str = "_tagrepair_";

/// A rollup table, whose rows are told apart by their tags.
pub struct Table {
    pub name: &'static str,
    view: &'static str,
    /// The columns that identify a row, next to its tags.
    pub keys: &'static str,
    pub columns: &'static str,
    /// The columns of rows that turn out to be one.
    pub merged: &'static str,
}

const POINTS: Table = Table {
    name: "",
    view: "",
    keys: "project_id, name, recorded_at",
    columns: "min_val, max_val, sum_val, count_val",
    merged: "minMergeState(min_val), maxMergeState(max_val), sumMergeState(sum_val), countMergeState(count_val)",
};
const HISTOGRAMS: Table = Table {
    name: "",
    view: "",
    keys: "project_id, name, recorded_at, release, env, os, os_major, client, client_major, form_factor, device_class, network, country, view",
    columns: "cnt, total, min_val, max_val, zero_cnt, buckets, weight_squares",
    merged: "sum(cnt), sum(total), min(min_val), max(max_val), sum(zero_cnt), sumMap(buckets.1, buckets.2), sum(if(weight_squares > 0, weight_squares, cnt * 1000))",
};

pub const TABLES: &[Table] = &[
    Table {
        name: "metric_points_1h",
        view: "metric_points_1h_mv",
        ..POINTS
    },
    Table {
        name: "metric_points_1d",
        view: "metric_points_1d_mv",
        ..POINTS
    },
    Table {
        name: "metric_histograms_1h",
        view: "metric_histograms_1h_mv",
        ..HISTOGRAMS
    },
    Table {
        name: "metric_histograms_1d",
        view: "metric_histograms_1d_mv",
        ..HISTOGRAMS
    },
];

/// A partition to repair.
pub struct Work {
    pub table: &'static Table,
    pub partition: String,
    /// The days of the last year with unsorted rows, oldest first, and how many.
    pub days: Vec<(NaiveDate, i64)>,
    /// The merged rows of an earlier pass, which may be in their table already.
    pub staged: Option<Staged>,
}

impl Work {
    pub fn rows(&self) -> i64 {
        self.days.iter().map(|(_, rows)| rows).sum()
    }
}

/// A staging table: the merged rows of a partition, from its first day with unsorted ones on.
#[derive(Clone, Debug, PartialEq)]
pub struct Staged {
    pub name: String,
    pub since: NaiveDate,
}

impl Staged {
    pub fn new(table: &str, partition: &str, since: NaiveDate) -> Self {
        Self {
            name: format!("{table}{STAGED}{partition}_{}", since.format("%Y%m%d")),
            since,
        }
    }

    /// Reads the partition and the first day back from the name.
    fn parse(table: &str, name: &str) -> anyhow::Result<(String, Self)> {
        let parsed = name
            .strip_prefix(table)
            .and_then(|rest| rest.strip_prefix(STAGED))
            .and_then(|rest| rest.rsplit_once('_'))
            .filter(|(partition, _)| !partition.is_empty());
        let since = |day: &str| NaiveDate::parse_from_str(day, "%Y%m%d").ok();
        let (partition, since) = parsed
            .and_then(|(partition, day)| Some((partition, since(day)?)))
            .with_context(|| {
                format!("staging table {name} is not named <partition>_<first day>")
            })?;
        let name = name.into();
        Ok((partition.into(), Self { name, since }))
    }
}

/// Finds the work for one table, in the order it is done.
pub fn scan(
    clickhouse: &Store,
    table: &'static Table,
    today: NaiveDate,
) -> anyhow::Result<Vec<Work>> {
    require_sorted_view(clickhouse, table)?;
    let started = Instant::now();
    let mut scan = Scan {
        clickhouse,
        table,
        found: vec![],
    };
    scan.staged()
        .and_then(|()| scan.unsorted(today))
        .with_context(|| format!("{}: listing partitions", table.name))?;
    let found = scan.found;
    Event::new("table_scanned")
        .with("table", table.name)
        .with("partitions", found.len())
        .with("rows", found.iter().map(Work::rows).sum::<i64>())
        .with("took_ms", started.elapsed().as_millis())
        .log();
    Ok(found)
}

/// While the view still writes unsorted tags, merged rows could split again.
fn require_sorted_view(clickhouse: &Store, table: &Table) -> anyhow::Result<()> {
    let sorted = count(
        clickhouse,
        "SELECT count() FROM system.tables WHERE database = currentDatabase() AND name = ? AND position(as_select, 'mapSort(') > 0",
        &[text(table.view)],
    )
    .with_context(|| format!("{}: reading the view", table.view))?;
    ensure!(
        sorted > 0,
        "{} does not sort tags, so rows of {} cannot be merged safely",
        table.view,
        table.name
    );
    Ok(())
}

struct Scan<'a> {
    clickhouse: &'a Store,
    table: &'static Table,
    found: Vec<Work>,
}

impl Scan<'_> {
    /// The work for a partition, new when it was not found yet.
    fn work(&mut self, partition: &str) -> &mut Work {
        let known = self.found.iter().position(|w| w.partition == partition);
        let index = known.unwrap_or_else(|| {
            self.found.push(Work {
                table: self.table,
                partition: partition.into(),
                days: vec![],
                staged: None,
            });
            self.found.len() - 1
        });
        &mut self.found[index]
    }

    fn staged(&mut self) -> anyhow::Result<()> {
        let rows = self.clickhouse.query(
            "SELECT name FROM system.tables WHERE database = currentDatabase() AND startsWith(name, ?) ORDER BY name",
            &[text(format!("{}{STAGED}", self.table.name))],
        )?;
        for row in rows {
            let name: String = row.get(0)?;
            let (partition, staged) = Staged::parse(self.table.name, &name)?;
            let work = self.work(&partition);
            if let Some(other) = &work.staged {
                anyhow::bail!(
                    "partition {partition} is staged twice, in {} and {name}",
                    other.name
                );
            }
            work.staged = Some(staged);
        }
        Ok(())
    }

    fn unsorted(&mut self, today: NaiveDate) -> anyhow::Result<()> {
        let sql = format!(
            "SELECT _partition_id, count() FROM {} WHERE {ON_DAY} AND {UNSORTED} GROUP BY _partition_id ORDER BY _partition_id DESC",
            self.table.name
        );
        let year_ago = today.checked_sub_months(Months::new(12)).unwrap_or(today);
        let days = days_back(today, year_ago);
        let mut total = 0;
        let mut reported = Instant::now();
        for (index, day) in days.iter().enumerate() {
            let rows = self.clickhouse.query(&sql, &[text(day)]);
            for row in rows.with_context(|| day.to_string())? {
                let partition: String = row.get(0)?;
                let count: i64 = row.get(1)?;
                self.work(&partition).days.push((*day, count));
                total += count;
            }
            if reported.elapsed() >= PROGRESS_EVERY {
                reported = Instant::now();
                Event::new("scan_running")
                    .with("table", self.table.name)
                    .with("day", day)
                    .with("position", format!("{}/{}", index + 1, days.len()))
                    .with("rows", total)
                    .log();
            }
        }
        for work in &mut self.found {
            work.days.sort_unstable();
        }
        Ok(())
    }
}

/// The days from `today` back to `first`, both included.
pub fn days_back(today: NaiveDate, first: NaiveDate) -> Vec<NaiveDate> {
    let mut days: Vec<_> = first.iter_days().take_while(|day| *day <= today).collect();
    days.reverse();
    days
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_staging_table_names_its_partition_and_first_day() {
        const TABLE: &str = "metric_points_1h";
        let since = NaiveDate::from_ymd_opt(2026, 1, 5).unwrap();
        let staged = Staged::new(TABLE, "20260102", since);
        assert_eq!(staged.name, "metric_points_1h_tagrepair_20260102_20260105");
        assert_eq!(
            Staged::parse(TABLE, &staged.name).unwrap(),
            ("20260102".into(), staged)
        );
        assert!(Staged::parse(TABLE, "metric_points_1h_tagrepair_x").is_err());
    }

    #[test]
    fn days_count_back_to_the_first() {
        let today = NaiveDate::from_ymd_opt(2026, 3, 2).unwrap();
        let first = NaiveDate::from_ymd_opt(2026, 2, 28).unwrap();
        let days = days_back(today, first);
        let days: Vec<_> = days.iter().map(ToString::to_string).collect();
        assert_eq!(days, ["2026-03-02", "2026-03-01", "2026-02-28"]);
        assert!(days_back(first, today).is_empty());
    }
}
