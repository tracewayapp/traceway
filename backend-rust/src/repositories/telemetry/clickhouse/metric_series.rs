//! The samples of ClickHouse, which keeps those as they were sent for a week, and those of every
//! minute, hour and day longer.

use chrono::Utc;

const MINUTE: i64 = 60_000;
const HOUR: i64 = 60 * MINUTE;
const DAY: i64 = 24 * HOUR;

/// The tags of a series in one order.
pub const SERIES: &str = "mapSort(tags)";

/// The finest step at least as long as `step` at which samples from `start` on are still kept.
/// 0 stands for the samples as they were sent.
pub fn retained(start: i64, step: i64) -> i64 {
    let age = Utc::now().timestamp_millis().saturating_sub(start);
    // A day less than they are kept for, since expired rows are not removed at once.
    let kept = match age / DAY {
        ..6 => 0,
        6..29 => MINUTE,
        29..364 => HOUR,
        _ => DAY,
    };
    step.max(kept)
}

fn table(step: i64) -> &'static str {
    match step {
        MINUTE => "metric_points_1m",
        HOUR => "metric_points_1h",
        DAY => "metric_points_1d",
        _ => "metric_points",
    }
}

/// The smallest table that knows every series with samples from `start` on, and the start of the
/// first of its buckets.
pub fn discovery(start: i64) -> (&'static str, i64) {
    let step = retained(start, MINUTE);
    (table(step), start.div_euclid(step) * step)
}

/// Reads the average, the least and the most of each series in every step.
pub fn samples_sql(step: i64, filter: &str, limit: usize) -> String {
    format!(
        "SELECT name,mapSort(tags) AS series,toUnixTimestamp64Milli(recorded_at) AS bucket,sumMerge(sum_val)/countMerge(count_val),minMerge(min_val),maxMerge(max_val) FROM {} {filter} GROUP BY name,series,recorded_at ORDER BY bucket LIMIT {limit}",
        table(step)
    )
}

/// Narrows the rows to those with a tag. An underscore in the name may stand for any character,
/// so SQL compares it with a pattern, and the labels are checked again once they are read.
pub fn tag_filter(name: &str, value: &str, args: &mut Vec<String>) -> String {
    let is_exact = !name.contains('_');
    if is_exact {
        args.extend([name.to_owned(), value.to_owned()]);
        " AND tags[?]=?".into()
    } else {
        let like = name.replace('\\', "\\\\").replace('%', "\\%");
        args.extend([value.to_owned(), like, value.to_owned()]);
        " AND has(mapValues(tags),?) AND arrayExists((k,v)->k LIKE ? AND v=?,mapKeys(tags),mapValues(tags))".into()
    }
}
