use super::*;
use metrics::histogram::{self, Histogram};
use promql_parser::label::{MatchOp, Matcher};
use std::cell::{Cell, RefCell};
use std::collections::HashMap;
use std::rc::Rc;

pub(crate) const MAX_METRICS: usize = 200;
pub(crate) const MAX_SERIES: usize = 10_000;
pub(crate) const MAX_SAMPLES: usize = 5_000_000;
pub(crate) const MAX_METADATA_SERIES: usize = 100_000;

pub(crate) fn escape(name: &str, metric: bool) -> String {
    name.chars()
        .enumerate()
        .map(|(i, c)| {
            if c == '_'
                || c.is_ascii_alphabetic()
                || i > 0 && c.is_ascii_digit()
                || metric && c == ':'
            {
                c
            } else {
                '_'
            }
        })
        .collect()
}

fn names_label(function: &str, i: usize) -> bool {
    match function {
        "label_replace" => i == 1 || i == 3,
        "label_join" => i == 1 || i >= 3,
        "sort_by_label" | "sort_by_label_desc" => i >= 1,
        _ => false,
    }
}

/// The metric and label names a query writes, so a stored name is shown the way the
/// query refers to it: host.name comes back as host_name to a query that writes host_name.
#[derive(Default, Clone)]
pub(crate) struct Names {
    metrics: BTreeSet<String>,
    pub(crate) labels: BTreeSet<String>,
}
impl Names {
    pub fn of(e: &Expr) -> Self {
        let mut names = Self::default();
        names.visit(e);
        names
    }
    fn visit(&mut self, e: &Expr) {
        let modifier = |names: &mut Self, m: &Option<LabelModifier>| {
            if let Some(LabelModifier::Include(l) | LabelModifier::Exclude(l)) = m {
                names.labels.extend(l.labels.iter().cloned())
            }
        };
        match e {
            Expr::VectorSelector(v) => self.add(&matchers(v)),
            Expr::MatrixSelector(m) => self.add(&matchers(&m.vs)),
            Expr::Extension(_) => {
                if let Some(m) = modifiers::extended(e) {
                    self.add(&matchers(&m.selector.vs))
                }
            }
            Expr::Aggregate(a) => {
                modifier(self, &a.modifier);
                self.visit(&a.expr);
                if let Some(p) = &a.param {
                    self.visit(p)
                }
            }
            Expr::Binary(b) => {
                if let Some(m) = &b.modifier {
                    modifier(self, &m.matching);
                    if let Some(l) = m.card.labels() {
                        self.labels.extend(l.labels.iter().cloned())
                    }
                }
                self.visit(&b.lhs);
                self.visit(&b.rhs);
            }
            Expr::Call(f) => {
                for (i, a) in f.args.args.iter().enumerate() {
                    if let Expr::StringLiteral(s) = &**a
                        && names_label(f.func.name, i)
                    {
                        self.labels.insert(s.val.clone());
                    }
                    self.visit(a)
                }
            }
            Expr::Subquery(s) => self.visit(&s.expr),
            Expr::Unary(u) => self.visit(&u.expr),
            Expr::Paren(p) => self.visit(&p.expr),
            _ => {}
        }
    }
    pub fn add(&mut self, matchers: &[Matcher]) {
        for m in matchers {
            if m.name != "__name__" {
                self.labels.insert(m.name.clone());
            } else if m.op == MatchOp::Equal {
                self.metrics.insert(m.value.clone());
            }
        }
    }
    fn metric_name(&self, name: &str) -> String {
        let escaped = escape(name, true);
        if escaped != name && self.metrics.contains(&escaped) && !self.metrics.contains(name) {
            escaped
        } else {
            name.into()
        }
    }
    fn label_names(&self, key: &str) -> Vec<String> {
        let escaped = escape(key, false);
        if escaped == key || !self.labels.contains(&escaped) {
            vec![key.into()]
        } else if self.labels.contains(key) {
            vec![key.into(), escaped]
        } else {
            vec![escaped]
        }
    }
    /// A tag spelled exactly as a label goes first; a tag named __name__ never replaces
    /// the metric name.
    pub fn labels(&self, name: &str, tags: &Labels) -> Labels {
        let mut out = Labels::new();
        out.insert("__name__".into(), self.metric_name(name));
        let keys = tags.iter().filter(|(_, v)| !v.is_empty());
        for (key, value) in keys.clone() {
            if !out.contains_key(key) && self.label_names(key).contains(key) {
                out.insert(key.clone(), value.clone());
            }
        }
        for (key, value) in keys {
            for label in self.label_names(key) {
                out.entry(label).or_insert_with(|| value.clone());
            }
        }
        out
    }
}

pub(crate) fn matchers(v: &VectorSelector) -> Vec<Matcher> {
    let mut out = vec![];
    if let Some(name) = &v.name {
        out.push(Matcher::new(MatchOp::Equal, "__name__", name));
    }
    out.extend(v.matchers.matchers.iter().cloned());
    out
}
fn matches_name(m: &Matcher, name: &str) -> bool {
    let escaped = escape(name, true);
    if matches!(m.op, MatchOp::NotEqual | MatchOp::NotRe(_)) {
        m.is_match(name) && m.is_match(&escaped)
    } else {
        m.is_match(name) || m.is_match(&escaped)
    }
}
pub(crate) fn match_all(matchers: &[Matcher], labels: &Labels) -> bool {
    matchers
        .iter()
        .all(|m| m.is_match(labels.get(&m.name).map_or("", String::as_str)))
}
fn selector_string(matchers: &[Matcher]) -> String {
    format!(
        "{{{}}}",
        matchers
            .iter()
            .map(|m| m.to_string())
            .collect::<Vec<_>>()
            .join(", ")
    )
}
fn too_many_samples() -> Error {
    validation(&format!(
        "the query reads more than {MAX_SAMPLES} samples; shorten the range, raise the step or add label matchers"
    ))
}

#[derive(Default)]
pub(crate) struct Selected {
    pub floats: Vec<(Labels, Vec<(i64, f64)>)>,
    pub hists: Vec<(Labels, Vec<(i64, Histogram)>)>,
    pub warnings: Vec<String>,
}

/// Reads the series of one selector at a time: only the metrics it names, with its
/// equality matchers pushed into SQL, charged against the query's sample budget.
pub(crate) struct Store<'a> {
    db: &'a telemetry::Connection,
    id: &'a str,
    from: i64,
    to: i64,
    step: i64,
    counters: BTreeSet<String>,
    names: Names,
    series_only: bool,
    points: Vec<String>,
    hists: Vec<String>,
    budget: Cell<usize>,
    pub(super) warnings: RefCell<BTreeSet<String>>,
    cache: RefCell<HashMap<(String, &'static str), Rc<Selected>>>,
}

fn distinct(
    db: &telemetry::Connection,
    sql: &str,
    id: &str,
    from: i64,
    to: i64,
) -> Result<Vec<String>> {
    let mut stmt = db.prepare(sql)?;
    let mut rows = stmt.query(telemetry::params![id, timestamp(from)?, timestamp(to)?])?;
    let mut out = vec![];
    while let Some(row) = rows.next()? {
        out.push(row.get(0)?)
    }
    Ok(out)
}

impl<'a> Store<'a> {
    #[allow(clippy::too_many_arguments)]
    pub fn new(
        db: &'a telemetry::Connection,
        id: &'a str,
        from: i64,
        to: i64,
        step: i64,
        registry: &Registry,
        names: Names,
        series_only: bool,
    ) -> Result<Self> {
        let points_from = if series_only { from } else { from - step };
        let points = if cfg!(feature = "pgch") {
            distinct(
                db,
                "SELECT DISTINCT name FROM metric_points_1d WHERE project_id=? AND recorded_at BETWEEN ? AND ?",
                id,
                points_from - 86_400_000,
                to,
            )?
        } else {
            distinct(
                db,
                "SELECT DISTINCT name FROM metric_points WHERE project_id=? AND recorded_at BETWEEN ? AND ?",
                id,
                points_from,
                to,
            )?
        };
        let (table, start) = histogram::discovery(date(&timestamp(from - 60_000)?)?);
        let hists = distinct(
            db,
            &format!(
                "SELECT DISTINCT name FROM {table} WHERE project_id=? AND recorded_at BETWEEN ? AND ?"
            ),
            id,
            start.timestamp_millis(),
            to,
        )?;
        Ok(Self {
            db,
            id,
            from,
            to,
            step,
            counters: registry
                .iter()
                .filter(|(_, m)| m.0 == "counter")
                .map(|(k, _)| k.clone())
                .collect(),
            names,
            series_only,
            points,
            hists,
            budget: Cell::new(MAX_SAMPLES),
            warnings: RefCell::default(),
            cache: RefCell::default(),
        })
    }

    pub fn select(&self, all: &[Matcher], pick: &'static str) -> Result<Rc<Selected>> {
        let pick = if self.step == 0 || self.series_only {
            ""
        } else {
            pick
        };
        let key = (selector_string(all), pick);
        if let Some(found) = self.cache.borrow().get(&key) {
            return Ok(found.clone());
        }
        let selected = Rc::new(self.read(all, pick).map_err(|e| match e.status() {
            422 if !self.series_only => validation(&format!("expanding series: {}", e.message())),
            _ => e,
        })?);
        self.cache.borrow_mut().insert(key, selected.clone());
        Ok(selected)
    }

    fn read(&self, all: &[Matcher], pick: &str) -> Result<Selected> {
        let (by_name, by_label): (Vec<_>, Vec<_>) =
            all.iter().cloned().partition(|m| m.name == "__name__");
        // A name stored exactly as written is the only one it selects.
        let exact = by_name
            .iter()
            .filter(|m| {
                m.op == MatchOp::Equal
                    && (self.points.contains(&m.value) || self.hists.contains(&m.value))
            })
            .map(|m| m.value.clone())
            .next_back();
        let accepts = |name: &String| {
            exact.as_ref().is_none_or(|e| e == name)
                && by_name.iter().all(|m| matches_name(m, name))
        };
        let hists: Vec<_> = self.hists.iter().filter(|n| accepts(n)).cloned().collect();
        let points: Vec<_> = self
            .points
            .iter()
            .filter(|n| !self.hists.contains(n) && accepts(n))
            .cloned()
            .collect();
        if !self.series_only && points.len() + hists.len() > MAX_METRICS {
            return Err(validation(&format!(
                "the selector {} matches {} metrics; select at most {MAX_METRICS} by naming the metric",
                selector_string(all),
                points.len() + hists.len()
            )));
        }
        let filters: Vec<_> = by_label
            .iter()
            .filter(|m| m.op == MatchOp::Equal && !m.value.is_empty())
            .map(|m| (m.name.clone(), m.value.clone()))
            .collect();
        let mut out = Selected::default();
        let mut cut = false;
        if !points.is_empty() {
            cut = self.read_points(&mut out, &points, &filters, &by_label, pick)?;
        }
        if self.series_only && !hists.is_empty() {
            self.hist_series(&mut out, &hists, &by_label)?;
        } else {
            for name in &hists {
                self.read_hists(&mut out, name, &by_label)?;
            }
        }
        if self.series_only {
            if out.floats.len() + out.hists.len() > MAX_METADATA_SERIES {
                out.floats
                    .extend(out.hists.drain(..).map(|(l, _)| (l, vec![])));
                out.floats.sort_by(|a, b| a.0.cmp(&b.0));
                out.floats.truncate(MAX_METADATA_SERIES);
                out.warnings.push(format!("PromQL warning: more than {MAX_METADATA_SERIES} series match; the answer covers the first {MAX_METADATA_SERIES}"));
            } else if cut {
                out.warnings.push(format!("PromQL warning: the lookup stopped after {MAX_METADATA_SERIES} series, before every label matcher was applied; matching series past them may be missing"));
            }
            return Ok(out);
        }
        if out.floats.len() + out.hists.len() > MAX_SERIES {
            return Err(validation(&format!(
                "the selector {} matches more than {MAX_SERIES} series; add label matchers",
                selector_string(all)
            )));
        }
        Ok(out)
    }

    fn filter_sql(&self, filters: &[(String, String)], args: &mut Vec<String>) -> String {
        let mut sql = String::new();
        for (key, value) in filters {
            let exact = !key.contains('_');
            if cfg!(feature = "pgch") {
                if exact {
                    sql += " AND tags[?]=?";
                    args.extend([key.clone(), value.clone()]);
                } else {
                    sql += " AND has(mapValues(tags),?) AND arrayExists((k,v)->k LIKE ? AND v=?,mapKeys(tags),mapValues(tags))";
                    args.extend([
                        value.clone(),
                        key.replace('\\', "\\\\").replace('%', "\\%"),
                        value.clone(),
                    ]);
                }
                continue;
            }
            let (compare, value_sql) = if cfg!(feature = "duckdb") {
                ("LIKE ? ESCAPE '\\'", "json_extract_string(j.value,'$')")
            } else {
                ("GLOB ?", "j.value")
            };
            let pattern = if exact {
                key.clone()
            } else if cfg!(feature = "duckdb") {
                key.replace('\\', "\\\\").replace('%', "\\%")
            } else {
                key.replace('[', "[[]")
                    .replace('*', "[*]")
                    .replace('?', "[?]")
                    .replace('_', "?")
            };
            let op = if exact { "= ?" } else { compare };
            sql += &format!(
                " AND EXISTS (SELECT 1 FROM json_each(metric_points.tags) AS j WHERE j.key {op} AND {value_sql}=?)"
            );
            args.extend([pattern, value.clone()]);
        }
        sql
    }

    fn read_points(
        &self,
        out: &mut Selected,
        names: &[String],
        filters: &[(String, String)],
        by_label: &[Matcher],
        pick: &str,
    ) -> Result<bool> {
        let marks = vec!["?"; names.len()].join(",");
        let mut args: Vec<String> = vec![self.id.into()];
        args.extend(names.iter().cloned());
        let (table, from) = if self.series_only {
            rollup::discovery(self.from)
        } else if self.step > 0 {
            (
                rollup::table(self.step),
                self.from.div_euclid(self.step) * self.step - self.step,
            )
        } else {
            ("metric_points", self.from)
        };
        args.extend([timestamp(from)?, timestamp(self.to)?]);
        let filter = self.filter_sql(filters, &mut args);
        let where_ = format!(
            "WHERE project_id=? AND name IN ({marks}) AND recorded_at BETWEEN ? AND ?{filter}"
        );
        let limit = if self.series_only {
            MAX_METADATA_SERIES + 1
        } else {
            self.budget.get() + 1
        };
        let sql = if self.series_only {
            let tags = if cfg!(feature = "pgch") {
                "mapSort(tags)"
            } else {
                "tags"
            };
            format!(
                "SELECT name,{tags} AS series FROM {table} {where_} GROUP BY name,series LIMIT {limit}"
            )
        } else if self.step == 0 {
            format!(
                "SELECT name,tags,recorded_at,value FROM metric_points {where_} ORDER BY recorded_at LIMIT {limit}"
            )
        } else if cfg!(feature = "pgch") {
            format!(
                "SELECT name,mapSort(tags) AS series,toUnixTimestamp64Milli(recorded_at) AS bucket,sumMerge(sum_val)/countMerge(count_val),minMerge(min_val),maxMerge(max_val) FROM {table} {where_} GROUP BY name,series,recorded_at ORDER BY bucket LIMIT {limit}"
            )
        } else {
            let seconds = self.step / 1000;
            let bucket = if cfg!(feature = "duckdb") {
                format!("CAST(floor(epoch(recorded_at)/{seconds}) AS BIGINT)")
            } else {
                format!("(unixepoch(substr(recorded_at,1,19))/{seconds})")
            };
            format!(
                "SELECT name,tags,{bucket}*{} AS bucket,avg(value),min(value),max(value) FROM metric_points {where_} GROUP BY name,tags,bucket ORDER BY bucket LIMIT {limit}",
                self.step
            )
        };
        let mut stmt = self.db.prepare(&sql)?;
        let mut rows = stmt.query(telemetry::params_from_iter(args))?;
        let mut stored = indexmap::IndexMap::<(String, String), Vec<(i64, f64)>>::new();
        let mut read = 0usize;
        while let Some(row) = rows.next()? {
            read += 1;
            if read >= limit && !self.series_only {
                return Err(too_many_samples());
            }
            let key = (row.get::<_, String>(0)?, row.get::<_, String>(1)?);
            let points = stored.entry(key).or_default();
            if self.series_only {
                continue;
            }
            if self.step == 0 {
                let at = date(&display_date(row.get(2)?))?.timestamp_millis();
                points.push((at, row.get(3)?));
                continue;
            }
            // A bucket is visible only once its last sample is known.
            let at = row.get::<_, i64>(2)? + self.step;
            if at > self.to {
                continue;
            }
            let value = match pick {
                "min" => row.get(4)?,
                "max" => row.get(5)?,
                _ if self.counters.contains(&row.get::<_, String>(0)?) => row.get(5)?,
                _ => row.get(3)?,
            };
            points.push((at, value));
        }
        if !self.series_only {
            self.budget.set(self.budget.get() - read);
        }
        let mut groups = indexmap::IndexMap::<Labels, Vec<(bool, Vec<(i64, f64)>)>>::new();
        for ((name, tags), points) in stored {
            let tags: Labels = serde_json::from_str(&tags).map_err(internal)?;
            let labels = self.names.labels(&name, &tags);
            if !match_all(by_label, &labels) {
                continue;
            }
            groups
                .entry(labels)
                .or_default()
                .push((self.counters.contains(&name), points));
        }
        for (labels, mut group) in groups {
            let points = if group.len() == 1 {
                group.pop().unwrap().1
            } else if group[0].0 {
                sum_counters(group.into_iter().map(|g| g.1).collect())
            } else {
                interleave(group.into_iter().map(|g| g.1).collect(), pick)
            };
            out.floats.push((labels, points));
        }
        Ok(self.series_only && read >= limit)
    }

    fn hist_series(
        &self,
        out: &mut Selected,
        names: &[String],
        by_label: &[Matcher],
    ) -> Result<()> {
        let marks = vec!["?"; names.len()].join(",");
        let (table, from) = histogram::discovery(date(&timestamp(self.from)?)?);
        let sql = format!(
            "SELECT DISTINCT name,{} FROM {table} WHERE project_id=? AND name IN ({marks}) AND recorded_at BETWEEN ? AND ? LIMIT {}",
            *histogram::DIMENSIONS,
            MAX_METADATA_SERIES + 1
        );
        let mut args: Vec<String> = vec![self.id.into()];
        args.extend(names.iter().cloned());
        args.extend([stamp(from), timestamp(self.to)?]);
        let mut stmt = self.db.prepare(&sql)?;
        let mut rows = stmt.query(telemetry::params_from_iter(args))?;
        let mut found = BTreeSet::new();
        while let Some(row) = rows.next()? {
            let tags: Labels = serde_json::from_value(row.get(1)?).map_err(internal)?;
            let labels = self.names.labels(&row.get::<_, String>(0)?, &tags);
            if match_all(by_label, &labels) {
                found.insert(labels);
            }
        }
        out.hists.extend(found.into_iter().map(|l| (l, vec![])));
        Ok(())
    }

    fn read_hists(&self, out: &mut Selected, name: &str, by_label: &[Matcher]) -> Result<()> {
        // A long range at a short step is read at wider intervals, as Go does.
        let mut step = (self.step / 1000).max(60);
        let intervals = |step: i64| (self.to - self.from) / (step * 1000) + 2;
        while intervals(step) > 2000 {
            step = (step / 60 * intervals(step) / 2000).max(step / 60 + 1) * 60;
        }
        let max = MAX_SERIES.min(self.budget.get() / intervals(step).max(1) as usize);
        if max == 0 {
            return Err(too_many_samples());
        }
        let from = date(&timestamp(self.from - step * 1000)?)?;
        let to = date(&timestamp(self.to)?)?;
        let (groups, truncated) =
            histogram::groups(self.db, self.id, name, (from, to), step, max, |tags| {
                let labels = self.names.labels(name, tags);
                Ok(match_all(by_label, &labels).then_some(labels))
            })?;
        if truncated {
            self.warnings.borrow_mut().insert(format!(
                "PromQL warning: {name} has more than {max} series; only the busiest are read"
            ));
        }
        let mut read = 0usize;
        for (labels, increments) in groups {
            // The store holds increments; Prometheus reads running totals at interval ends.
            let mut points = vec![];
            let mut running = Histogram::default();
            for (at, h) in histogram::spread(increments, step, from.timestamp(), to.timestamp()) {
                running.merge(h);
                read += running.buckets.len().max(1);
                if read > self.budget.get() {
                    return Err(too_many_samples());
                }
                let at = (at + step) * 1000;
                if at > self.from && at <= self.to {
                    points.push((at, running.clone()));
                }
            }
            out.hists.push((labels, points));
        }
        self.budget.set(self.budget.get() - read);
        Ok(())
    }
}

/// Counters are added up by their increases, so a reset of one is not hidden by the
/// growth of another.
pub(crate) fn sum_counters(group: Vec<Vec<(i64, f64)>>) -> Vec<(i64, f64)> {
    let mut increases = vec![];
    for points in group {
        let mut prev = 0.;
        for (i, (t, v)) in points.into_iter().enumerate() {
            increases.push((t, if i > 0 && v < prev { v } else { v - prev }));
            prev = v;
        }
    }
    increases.sort_by_key(|p| p.0);
    let mut out: Vec<(i64, f64)> = vec![];
    let mut sum = 0.;
    for (t, v) in increases {
        sum += v;
        match out.last_mut() {
            Some(last) if last.0 == t => last.1 = sum,
            _ => out.push((t, sum)),
        }
    }
    out
}

pub(crate) fn interleave(group: Vec<Vec<(i64, f64)>>, pick: &str) -> Vec<(i64, f64)> {
    let mut at = BTreeMap::<i64, (f64, f64)>::new();
    for (t, v) in group.into_iter().flatten() {
        match at.get_mut(&t) {
            None => {
                at.insert(t, (v, 1.));
            }
            Some(a) if pick == "max" => a.0 = a.0.max(v),
            Some(a) if pick == "min" => a.0 = a.0.min(v),
            Some(a) => {
                a.0 += v;
                a.1 += 1.
            }
        }
    }
    at.into_iter().map(|(t, (v, n))| (t, v / n)).collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn merges_duplicate_series() {
        assert_eq!(
            sum_counters(vec![
                vec![(1, 5.), (3, 8.), (5, 2.)],
                vec![(2, 10.), (3, 12.)]
            ]),
            vec![(1, 5.), (2, 15.), (3, 20.), (5, 22.)]
        );
        let gauges = vec![vec![(1, 1.), (2, 4.)], vec![(2, 2.), (3, 3.)]];
        assert_eq!(
            interleave(gauges.clone(), ""),
            vec![(1, 1.), (2, 3.), (3, 3.)]
        );
        assert_eq!(
            interleave(gauges.clone(), "max"),
            vec![(1, 1.), (2, 4.), (3, 3.)]
        );
        assert_eq!(interleave(gauges, "min"), vec![(1, 1.), (2, 2.), (3, 3.)]);
    }

    #[cfg(not(any(feature = "duckdb", feature = "pgch")))]
    #[test]
    fn charges_only_what_a_selector_reads() {
        let dir = std::env::temp_dir().join(format!("promql-store-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let db = telemetry::open(dir.join("t.db").to_str().unwrap()).unwrap();
        for (name, tags, n) in [
            ("a", r#"{"k":"1"}"#, 3),
            ("a", r#"{"k":"2"}"#, 3),
            ("b", "{}", 50),
        ] {
            for i in 0..n {
                db.execute(
                    "INSERT INTO metric_points(project_id,name,value,tags,recorded_at) VALUES('p',?,?,?,?)",
                    telemetry::params![name, i as f64, tags, timestamp(1_000_000 + i * 1000).unwrap()],
                )
                .unwrap();
            }
        }
        let store = Store::new(
            &db,
            "p",
            900_000,
            1_100_000,
            0,
            &Registry::new(),
            Names::default(),
            false,
        )
        .unwrap();
        store.budget.set(10);
        let a = |q: &str| store.select(&matchers(&selector(q).unwrap()), "");
        assert_eq!(a(r#"a{k="1"}"#).unwrap().floats.len(), 1);
        assert_eq!(store.budget.get(), 7);
        assert_eq!(a("a").unwrap().floats.len(), 2);
        assert_eq!(store.budget.get(), 1);
        assert_eq!(a(r#"a{k="1"}"#).unwrap().floats[0].1.len(), 3);
        assert!(
            a(r#"a{k="2"}"#)
                .err()
                .unwrap()
                .message()
                .contains("reads more than")
        );
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn shows_names_as_the_query_writes_them() {
        let names = Names::of(
            &parse_expr(r#"sum by (host_name) (http_requests{"host.name"="a"})"#).unwrap(),
        );
        let tags = Labels::from([("host.name".into(), "a".into()), ("x".into(), "".into())]);
        assert_eq!(
            names.labels("http.requests", &tags),
            Labels::from([
                ("__name__".into(), "http_requests".into()),
                ("host.name".into(), "a".into()),
                ("host_name".into(), "a".into())
            ])
        );
        let tags = Labels::from([
            ("host_name".into(), "b".into()),
            ("host.name".into(), "a".into()),
            ("__name__".into(), "c".into()),
        ]);
        assert_eq!(
            Names::of(&parse_expr("sum by (host_name) (m)").unwrap()).labels("m", &tags),
            Labels::from([
                ("__name__".into(), "m".into()),
                ("host_name".into(), "b".into())
            ])
        );
        assert_eq!(escape("a.b:c9", true), "a_b:c9");
        assert_eq!(escape("9a:b", false), "_a_b");
    }
}
