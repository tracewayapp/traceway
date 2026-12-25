//! Reads samples that are single numbers.

use std::collections::BTreeMap;

use indexmap::IndexMap;
use promql_parser::label::{MatchOp, Matcher};

use super::{MAX_METADATA_SERIES, Pick, Store, fits, too_many_samples};
use crate::{
    error::{Result, internal},
    query::Labels,
    repositories::telemetry::metric_series::{self, Points, Selection, Stored},
};

impl Store<'_> {
    /// The series of the metrics, and whether there may be more of them.
    pub(super) fn point_series(
        &self,
        metrics: &[&str],
        matchers: &[Matcher],
    ) -> Result<(Vec<Labels>, bool)> {
        let limit = MAX_METADATA_SERIES + 1;
        let mut series = IndexMap::<Labels, ()>::new();
        let tags = exact(matchers);
        let selection = self.selection(metrics, &tags);
        let read = metric_series::series(self.db, &selection, limit, |metric, tags| {
            let labels = self.labels(&metric, &tags)?;
            if fits(matchers, &labels) {
                series.insert(labels, ());
            }
            Ok(())
        })?;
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
    fn stored(&self, metrics: &[&str], matchers: &[Matcher], pick: Pick) -> Result<Stored> {
        let tags = exact(matchers);
        let read = metric_series::samples(
            self.db,
            &self.selection(metrics, &tags),
            self.reading.step,
            pick,
            |metric| self.counters.contains(metric),
            self.left.get() + 1,
        )?;
        let (stored, read) = read.ok_or_else(too_many_samples)?;
        self.spend(read)?;
        Ok(stored)
    }

    fn selection<'s>(
        &'s self,
        metrics: &'s [&'s str],
        tags: &'s [(&'s str, &'s str)],
    ) -> Selection<'s> {
        Selection {
            project: self.project,
            metrics,
            tags,
            from: self.reading.from,
            to: self.reading.to,
        }
    }
}

/// The labels that must have one value, which SQL can look for.
fn exact(matchers: &[Matcher]) -> Vec<(&str, &str)> {
    let matchers = matchers.iter();
    matchers
        .filter(|matcher| matcher.op == MatchOp::Equal && !matcher.value.is_empty())
        .map(|matcher| (matcher.name.as_str(), matcher.value.as_str()))
        .collect()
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
            },
            time::timestamp,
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
