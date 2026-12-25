//! Statistics of one endpoint's requests or one task's runs.

use serde::Serialize;

use crate::{
    db::telemetry::{self, QUANTILES, params_from_iter, quantile, tally},
    error::Result,
    models::run::Kind,
    repositories::telemetry::{
        quantiles::{percentile, runs},
        scope::Scope,
    },
};

/// Durations are in milliseconds. An endpoint that streams has none, and no Apdex.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Stats {
    count: i64,
    avg_duration: f64,
    median_duration: f64,
    p95_duration: f64,
    p99_duration: f64,
    throughput: f64,
    #[serde(flatten)]
    endpoint: Option<EndpointStats>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct EndpointStats {
    apdex: f64,
    error_rate: f64,
    is_stream: bool,
}

impl Stats {
    /// Of every run in `scope`, which covers `minutes`.
    pub fn read(
        db: &telemetry::Connection,
        scope: &Scope,
        kind: Kind,
        minutes: f64,
    ) -> Result<Self> {
        let (status, stream) = match kind {
            Kind::Task => ("0", "0"),
            Kind::Endpoint => ("e.status_code", "max(e.is_stream)"),
        };
        let quantiles = [0.5, 0.95, 0.99];
        let [p50, p95, p99] = quantiles.map(|q| quantile("e.duration", q));
        let sql = format!(
            "SELECT count(*),avg(e.duration),{p50},{p95},{p99},{stream},{},{},{} {}",
            tally(&format!("{status}>=500")),
            tally(&format!("e.duration<=500000000 AND {status}<500")),
            tally(&format!(
                "e.duration>500000000 AND e.duration<=2000000000 AND {status}<500"
            )),
            scope.from
        );
        let args = params_from_iter(scope.args.iter());
        let [
            count,
            mean,
            mut p50,
            mut p95,
            mut p99,
            stream,
            errors,
            satisfied,
            tolerating,
        ] = db.prepare(&sql)?.query_row(args, |row| {
            let mut numbers = [0.; 9];
            for (column, number) in numbers.iter_mut().enumerate() {
                *number = row.get::<_, Option<f64>>(column)?.unwrap_or_default();
            }
            Ok(numbers)
        })?;
        if !QUANTILES {
            let sql = format!("SELECT 0,'',e.duration {}", scope.from);
            runs(db, &sql, &scope.args, |_, _, sorted| {
                [p50, p95, p99] = quantiles.map(|q| percentile(sorted, q));
            })?;
        }
        let is_stream = stream != 0.;
        let measured = |value: f64| if is_stream { 0. } else { value };
        let millis = |nanos: f64| measured(nanos / 1e6);
        let runs = count.max(1.);
        Ok(Self {
            count: count as i64,
            avg_duration: millis(mean),
            median_duration: millis(p50),
            p95_duration: millis(p95),
            p99_duration: millis(p99),
            throughput: count / minutes.max(1.),
            endpoint: (kind == Kind::Endpoint).then(|| EndpointStats {
                apdex: measured((satisfied + tolerating * 0.5) / runs),
                error_rate: errors * 100. / runs,
                is_stream,
            }),
        })
    }
}
