use crate::db::telemetry;

pub use crate::repositories::telemetry::embedded::metric_points::*;

/// The last value of a group. SQLite reads the value from the row max(recorded_at) found.
pub const LAST: &str = "value,max(recorded_at)";

/// The `value` of each bucket of `step` seconds in a metric's points, which are bound as project, name,
/// first and last time, before what the `filters` bind.
///
/// Grouping would make a time out of the text of every point. The index has them in order: this looks
/// up where each bucket starts, passes over empty ones, and adds up what is between two starts. It
/// only holds from 1970 on, where all times are as long.
pub fn by_bucket(value: &str, filters: &str, step: i64) -> Option<String> {
    const POINTS: &str = "FROM metric_points WHERE project_id=?1 AND name=?2 AND recorded_at";
    let bucket = telemetry::bucket_of("min(recorded_at)", step);
    let start =
        |after: i64| format!("strftime('%Y-%m-%dT%H:%M:%S.000000000Z',bucket+{after},'unixepoch')");
    let (this, next) = (start(0), start(step));
    Some(format!(
        "WITH RECURSIVE slices(bucket) AS (
            SELECT {bucket} {POINTS}>=?3 AND recorded_at<=?4
            UNION ALL
            SELECT (SELECT {bucket} {POINTS}>={next} AND recorded_at<=?4)
            FROM slices WHERE bucket IS NOT NULL)
        SELECT bucket,(SELECT {value} {POINTS}>=max(?3,{this}) AND recorded_at<{next}
            AND +recorded_at<=?4{filters}) FROM slices WHERE bucket IS NOT NULL ORDER BY bucket",
        value = value.replace("count(*)", "nullif(count(*),0)"),
    ))
}

#[cfg(test)]
mod tests {
    use super::*;

    /// What `sql` finds for the metric `m` of the project `p` from 10:00:10.5 to 11:20.
    fn buckets(db: &telemetry::Connection, sql: &str, more: &[&str]) -> Vec<(i64, Option<f64>)> {
        let range = [
            "2026-03-01T10:00:10.500000000Z",
            "2026-03-01T11:20:00.000000000Z",
        ];
        let args = ["p", "m"].iter().chain(&range).chain(more);
        db.prepare(sql)
            .unwrap()
            .query_map(telemetry::params_from_iter(args), |row| {
                Ok((row.get(0)?, row.get(1)?))
            })
            .unwrap()
            .collect::<telemetry::Result<_>>()
            .unwrap()
    }

    #[test]
    fn buckets_are_those_of_a_grouping() {
        let folder = tempfile::tempdir().unwrap();
        let path = folder.path().join("traceway.db");
        let db = telemetry::open(path.to_str().unwrap()).unwrap();
        let add = |project: &str, name: &str, at: &str, value: f64, host: &str| {
            db.execute(
                "INSERT INTO metric_points(project_id,name,value,tags,recorded_at) VALUES (?,?,?,?,?)",
                telemetry::params![project, name, value, format!("{{\"host\":\"{host}\"}}"), at],
            )
            .unwrap();
        };
        // Several points a minute, none between 10:30 and 11:00, and some at the very ends.
        for minute in (0..30).chain(60..90) {
            for (n, second) in [
                "00.000000000",
                "10.500000000",
                "10.499999999",
                "59.999999999",
            ]
            .iter()
            .enumerate()
            {
                let at = format!(
                    "2026-03-01T{}:{:02}:{second}Z",
                    10 + minute / 60,
                    minute % 60
                );
                let value = (minute * 7 + n * 3) as f64 / 2.;
                add("p", "m", &at, value, if n % 2 == 0 { "a" } else { "b" });
                add("p", "other", &at, 1000., "a");
                add("q", "m", &at, 1000., "a");
            }
        }
        let filter = " AND json_extract(tags,?)=?";
        for step in [7, 60, 300, 3600] {
            for value in [
                "avg(value)",
                "sum(value)",
                "min(value)",
                "max(value)",
                "count(*)",
            ] {
                for (filters, more) in [("", &[][..]), (filter, &["$.\"host\"", "b"][..])] {
                    let grouped = format!(
                        "SELECT {} AS bucket,{value} FROM metric_points WHERE project_id=? AND name=?
                        AND recorded_at BETWEEN ? AND ?{filters} GROUP BY bucket ORDER BY bucket",
                        telemetry::bucket_of("recorded_at", step)
                    );
                    let mut found = buckets(&db, &by_bucket(value, filters, step).unwrap(), more);
                    // A bucket whose points a filter leaves out has no value.
                    found.retain(|(_, value)| value.is_some());
                    assert_eq!(
                        found,
                        buckets(&db, &grouped, more),
                        "{value} {step} {filters}"
                    );
                }
            }
        }
        let nothing = by_bucket("avg(value)", "", 60).unwrap();
        db.execute("DELETE FROM metric_points", []).unwrap();
        assert!(buckets(&db, &nothing, &[]).is_empty());
    }
}
