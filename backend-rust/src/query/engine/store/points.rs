//! Reads samples that are single numbers.

use std::collections::BTreeMap;

use indexmap::IndexMap;
use promql_parser::label::{MatchOp, Matcher};

use super::{MAX_METADATA_SERIES, Pick, Store, fits, marks, too_many_samples};
use crate::{
    db::telemetry::params_from_iter,
    error::{Result, internal},
    query::{Labels, engine::rollup, timestamp},
    time::{date, display_date},
};

type Points = Vec<(i64, f64)>;

impl Store<'_> {
    /// The series of the metrics, and whether there may be more of them.
    pub(super) fn point_series(
        &self,
        metrics: &[&str],
        matchers: &[Matcher],
    ) -> Result<(Vec<Labels>, bool)> {
        let (table, from) = rollup::discovery(self.reading.from);
        let (filter, args) = self.filter(metrics, matchers, from)?;
        let tags = if cfg!(feature = "pgch") {
            "mapSort(tags)"
        } else {
            "tags"
        };
        let limit = MAX_METADATA_SERIES + 1;
        let mut statement = self.db.prepare(&format!(
            "SELECT name,{tags} AS series FROM {table} {filter} GROUP BY name,series LIMIT {limit}"
        ))?;
        let mut rows = statement.query(params_from_iter(args))?;
        let mut series = IndexMap::<Labels, ()>::new();
        let mut read = 0;
        while let Some(row) = rows.next()? {
            read += 1;
            let labels = self.labels(&row.get::<_, String>(0)?, &row.get::<_, String>(1)?)?;
            if fits(matchers, &labels) {
                series.insert(labels, ());
            }
        }
        Ok((series.into_keys().collect(), read >= limit))
    }

    pub(super) fn points(
        &self,
        metrics: &[&str],
        matchers: &[Matcher],
        pick: Pick,
    ) -> Result<Vec<(Labels, Points)>> {
        let mut groups = IndexMap::<Labels, (bool, Vec<Points>)>::new();
        for ((metric, tags), points) in self.stored(metrics, matchers, pick)? {
            let labels = self.labels(&metric, &tags)?;
            if fits(matchers, &labels) {
                let counts = self.counters.contains(metric.as_str());
                let (_, group) = groups.entry(labels).or_insert((counts, vec![]));
                group.push(points);
            }
        }
        // Stored series that only differ in what labels do not show are read as one.
        let merged = groups.into_iter().map(|(labels, (counts, mut group))| {
            let points = match group.len() {
                1 => group.remove(0),
                _ if counts => sum_counters(group),
                _ => interleave(group, pick),
            };
            (labels, points)
        });
        Ok(merged.collect())
    }

    fn labels(&self, metric: &str, tags: &str) -> Result<Labels> {
        let tags = serde_json::from_str(tags).map_err(internal)?;
        Ok(self.reading.names.labels(metric, &tags))
    }

    /// The samples of each stored series, by its metric and tags.
    fn stored(
        &self,
        metrics: &[&str],
        matchers: &[Matcher],
        pick: Pick,
    ) -> Result<IndexMap<(String, String), Points>> {
        let step = self.reading.step;
        let from = if step == 0 {
            self.reading.from
        } else {
            self.reading.from.div_euclid(step) * step - step
        };
        let (filter, args) = self.filter(metrics, matchers, from)?;
        let limit = self.left.get() + 1;
        let mut statement = self.db.prepare(&samples_sql(step, &filter, limit))?;
        let mut rows = statement.query(params_from_iter(args))?;
        let mut stored = IndexMap::<(String, String), Points>::new();
        let mut read = 0;
        while let Some(row) = rows.next()? {
            read += 1;
            if read >= limit {
                return Err(too_many_samples());
            }
            let metric: String = row.get(0)?;
            let is_counter = self.counters.contains(metric.as_str());
            let points = stored.entry((metric, row.get(1)?)).or_default();
            if step == 0 {
                let at = date(&display_date(row.get(2)?))?;
                points.push((at.timestamp_millis(), row.get(3)?));
                continue;
            }
            // A bucket counts from its end on, when its last sample is known.
            let end = row.get::<_, i64>(2)? + step;
            if end <= self.reading.to {
                // The largest value of a counter is its last one.
                let value = match pick {
                    Pick::Minimum => row.get(4)?,
                    Pick::Maximum => row.get(5)?,
                    Pick::Average if is_counter => row.get(5)?,
                    Pick::Average => row.get(3)?,
                };
                points.push((end, value));
            }
        }
        self.spend(read)?;
        Ok(stored)
    }

    /// The condition on the rows of the metrics from `from` on, and its parameters.
    fn filter(
        &self,
        metrics: &[&str],
        matchers: &[Matcher],
        from: i64,
    ) -> Result<(String, Vec<String>)> {
        let mut args = vec![self.project.to_owned()];
        args.extend(metrics.iter().map(|metric| (*metric).to_owned()));
        args.extend([timestamp(from)?, timestamp(self.reading.to)?]);
        let mut sql = format!(
            "WHERE project_id=? AND name IN ({}) AND recorded_at BETWEEN ? AND ?",
            marks(metrics)
        );
        for matcher in matchers {
            if matcher.op == MatchOp::Equal && !matcher.value.is_empty() {
                sql += &tag_filter(&matcher.name, &matcher.value, &mut args);
            }
        }
        Ok((sql, args))
    }
}

fn samples_sql(step: i64, filter: &str, limit: usize) -> String {
    if step == 0 {
        return format!(
            "SELECT name,tags,recorded_at,value FROM metric_points {filter} ORDER BY recorded_at LIMIT {limit}"
        );
    }
    if cfg!(feature = "pgch") {
        return format!(
            "SELECT name,mapSort(tags) AS series,toUnixTimestamp64Milli(recorded_at) AS bucket,sumMerge(sum_val)/countMerge(count_val),minMerge(min_val),maxMerge(max_val) FROM {} {filter} GROUP BY name,series,recorded_at ORDER BY bucket LIMIT {limit}",
            rollup::table(step)
        );
    }
    let seconds = step / 1000;
    let bucket = if cfg!(feature = "duckdb") {
        format!("CAST(floor(epoch(recorded_at)/{seconds}) AS BIGINT)")
    } else {
        format!("(unixepoch(substr(recorded_at,1,19))/{seconds})")
    };
    format!(
        "SELECT name,tags,{bucket}*{step} AS bucket,avg(value),min(value),max(value) FROM metric_points {filter} GROUP BY name,tags,bucket ORDER BY bucket LIMIT {limit}"
    )
}

/// Narrows the rows to those with a tag. An underscore in the name may stand for any character,
/// so SQL compares it with a pattern, and the labels are checked again once they are read.
fn tag_filter(name: &str, value: &str, args: &mut Vec<String>) -> String {
    let is_exact = !name.contains('_');
    let like = || name.replace('\\', "\\\\").replace('%', "\\%");
    if cfg!(feature = "pgch") {
        return if is_exact {
            args.extend([name.to_owned(), value.to_owned()]);
            " AND tags[?]=?".into()
        } else {
            args.extend([value.to_owned(), like(), value.to_owned()]);
            " AND has(mapValues(tags),?) AND arrayExists((k,v)->k LIKE ? AND v=?,mapKeys(tags),mapValues(tags))".into()
        };
    }
    let is_duckdb = cfg!(feature = "duckdb");
    let (comparison, pattern) = if is_exact {
        ("= ?", name.to_owned())
    } else if is_duckdb {
        ("LIKE ? ESCAPE '\\'", like())
    } else {
        // LIKE ignores case in SQLite.
        let pattern = name.replace('[', "[[]").replace('*', "[*]");
        ("GLOB ?", pattern.replace('?', "[?]").replace('_', "?"))
    };
    let stored = if is_duckdb {
        "json_extract_string(j.value,'$')"
    } else {
        "j.value"
    };
    args.extend([pattern, value.to_owned()]);
    format!(
        " AND EXISTS (SELECT 1 FROM json_each(metric_points.tags) AS j WHERE j.key {comparison} AND {stored}=?)"
    )
}

/// Adds counters up by their increases, so that the restart of one is not hidden by the growth of
/// another.
fn sum_counters(group: Vec<Points>) -> Points {
    let mut increases = vec![];
    for points in group {
        let mut before = 0.;
        for (i, (time, value)) in points.into_iter().enumerate() {
            let restarted = i > 0 && value < before;
            increases.push((time, if restarted { value } else { value - before }));
            before = value;
        }
    }
    increases.sort_by_key(|increase| increase.0);
    let mut sums = Points::new();
    let mut sum = 0.;
    for (time, increase) in increases {
        sum += increase;
        match sums.last_mut() {
            Some(last) if last.0 == time => last.1 = sum,
            _ => sums.push((time, sum)),
        }
    }
    sums
}

/// Joins series into one, with one of the values, or their average, where several have the time.
fn interleave(group: Vec<Points>, pick: Pick) -> Points {
    let mut times = BTreeMap::<i64, (f64, f64)>::new();
    for (time, value) in group.into_iter().flatten() {
        times
            .entry(time)
            .and_modify(|(sum, count)| match pick {
                Pick::Maximum => *sum = sum.max(value),
                Pick::Minimum => *sum = sum.min(value),
                Pick::Average => {
                    *sum += value;
                    *count += 1.;
                }
            })
            .or_insert((value, 1.));
    }
    let times = times.into_iter();
    times
        .map(|(time, (sum, count))| (time, sum / count))
        .collect()
}

#[cfg(test)]
mod tests {
    use super::{Pick, interleave, sum_counters};

    #[test]
    fn merges_series_with_the_same_labels() {
        assert_eq!(
            sum_counters(vec![
                vec![(1, 5.), (3, 8.), (5, 2.)],
                vec![(2, 10.), (3, 12.)]
            ]),
            [(1, 5.), (2, 15.), (3, 20.), (5, 22.)]
        );
        let gauges = vec![vec![(1, 1.), (2, 4.)], vec![(2, 2.), (3, 3.)]];
        for (pick, middle) in [
            (Pick::Average, 3.),
            (Pick::Maximum, 4.),
            (Pick::Minimum, 2.),
        ] {
            assert_eq!(
                interleave(gauges.clone(), pick),
                [(1, 1.), (2, middle), (3, 3.)]
            );
        }
    }

    #[cfg(not(any(feature = "duckdb", feature = "pgch")))]
    #[test]
    fn charges_only_what_a_selector_reads() {
        use std::{env, fs, process};

        use crate::{
            db::telemetry,
            query::{
                Registry,
                engine::store::{Names, Reading, Store},
                promql::parse_selector,
                timestamp,
            },
        };

        let dir = env::temp_dir().join(format!("promql-store-{}", process::id()));
        fs::create_dir_all(&dir).unwrap();
        let db = telemetry::open(dir.join("t.db").to_str().unwrap()).unwrap();
        for (name, tags, count) in [
            ("a", r#"{"k":"1"}"#, 3),
            ("a", r#"{"k":"2"}"#, 3),
            ("b", "{}", 50),
        ] {
            for i in 0..count {
                let at = timestamp(1_000_000 + i * 1000).unwrap();
                db.execute(
                    "INSERT INTO metric_points(project_id,name,value,tags,recorded_at) VALUES('p',?,?,?,?)",
                    telemetry::params![name, i as f64, tags, at],
                )
                .unwrap();
            }
        }
        let registry = Registry::new();
        let reading = Reading {
            from: 900_000,
            to: 1_100_000,
            step: 0,
            names: Names::default(),
            series_only: false,
        };
        let store = Store::new(&db, "p", &registry, reading).unwrap();
        store.left.set(10);
        let select = |selector| store.select(&parse_selector(selector).unwrap(), Pick::Average);
        assert_eq!(select(r#"a{k="1"}"#).unwrap().series.len(), 1);
        assert_eq!(store.left.get(), 7);
        assert_eq!(select("a").unwrap().series.len(), 2);
        assert_eq!(store.left.get(), 1);
        // What was read before costs nothing.
        assert_eq!(select(r#"a{k="1"}"#).unwrap().series[0].1.len(), 3);
        let refused = select(r#"a{k="2"}"#).err().unwrap();
        assert!(refused.message().contains("reads more than"));
        fs::remove_dir_all(dir).unwrap();
    }
}
