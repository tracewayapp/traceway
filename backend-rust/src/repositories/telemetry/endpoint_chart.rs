//! The stacked chart of endpoints: the five highest in a metric over time, and the rest together.

use super::{
    quantiles::{percentile, runs},
    scope::Scope,
    store::runs::TIME_SPENT,
};
use crate::{
    db::telemetry::{self, QUANTILES, params_from_iter, quantile},
    error::Result,
    models::run::Kind,
};

const SHOWN: usize = 5;
const REST: &str = "Other";

/// The endpoints it shows, and their values by the start of each `step` in seconds.
pub type Stacked = (Vec<String>, Vec<(i64, String, f64)>);

/// Charts the requests of `scope` that end when they are answered: a quantile of the durations, or
/// without one the time spent in all of them.
pub fn read(
    db: &telemetry::Connection,
    mut scope: Scope,
    quantile: Option<f64>,
    step: i64,
) -> Result<Stacked> {
    let kind = Kind::Endpoint;
    scope.and("e.is_stream=0", []);
    let measure = Measure {
        db,
        scope,
        quantile,
    };
    let tail = format!("ORDER BY v DESC LIMIT {SHOWN}");
    let mut top = measure.read("0", kind.column(), &[], &tail)?;
    if top.is_empty() {
        return Ok((vec![], vec![]));
    }
    top.sort_by(|(.., a), (.., b)| b.total_cmp(a));
    top.truncate(SHOWN);
    let mut endpoints: Vec<_> = top.into_iter().map(|(_, name, _)| name).collect();
    let category = format!(
        "CASE {}ELSE '{REST}' END",
        "WHEN e.endpoint=? THEN ? ".repeat(endpoints.len())
    );
    let names: Vec<_> = endpoints
        .iter()
        .flat_map(|name| [name.clone(), name.clone()])
        .collect();
    let points = measure.read(&telemetry::bucket(step), &category, &names, "ORDER BY b,c")?;
    if points.iter().any(|(_, name, _)| name == REST) && !endpoints.iter().any(|name| name == REST)
    {
        endpoints.push(REST.into());
    }
    Ok((endpoints, points))
}

struct Measure<'a> {
    db: &'a telemetry::Connection,
    scope: Scope,
    /// The quantile of the durations, or without one the time spent in all requests.
    quantile: Option<f64>,
}

impl Measure<'_> {
    /// The metric in milliseconds by `bucket` and `name`, whose parameters are `bound`.
    fn read(
        &self,
        bucket: &str,
        name: &str,
        bound: &[String],
        tail: &str,
    ) -> Result<Vec<(i64, String, f64)>> {
        let from = &self.scope.from;
        let args = [bound, &self.scope.args].concat();
        if let Some(q) = self.quantile
            && !QUANTILES
        {
            let mut points = vec![];
            let sql = format!("SELECT {bucket},{name},e.duration {from}");
            runs(self.db, &sql, &args, |bucket, name, sorted| {
                points.push((bucket, name, percentile(sorted, q) / 1e6));
            })?;
            return Ok(points);
        }
        let metric = match self.quantile {
            Some(q) => quantile("e.duration", q),
            None => TIME_SPENT.into(),
        };
        let sql = format!(
            "SELECT {bucket} AS b,{name} AS c,{metric}/1000000.0 AS v {from} GROUP BY b,c {tail}"
        );
        Ok(self
            .db
            .prepare_cached(&sql)?
            .query_map(params_from_iter(args.iter()), |row| {
                Ok((row.get(0)?, row.get(1)?, row.get(2)?))
            })?
            .collect::<telemetry::Result<_>>()?)
    }
}
