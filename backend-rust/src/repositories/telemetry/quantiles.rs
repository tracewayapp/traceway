//! Quantiles of durations for the store that cannot compute them itself.

use crate::{
    db::telemetry::{self, params_from_iter},
    error::Result,
};

/// The quantile of sorted values, interpolated as the stores that have the function do.
pub fn percentile(sorted: &[i64], q: f64) -> f64 {
    let Some(last) = sorted.len().checked_sub(1) else {
        return 0.;
    };
    let position = last as f64 * q;
    let low = sorted[position.floor() as usize] as f64;
    let high = sorted[position.ceil() as usize] as f64;
    low * (1. - position.fract()) + high * position.fract()
}

/// Reads (number, name, duration) rows, holding one group's durations at a time: `each` gets them
/// sorted.
pub fn runs(
    db: &telemetry::Connection,
    sql: &str,
    args: &[String],
    mut each: impl FnMut(i64, String, &[i64]),
) -> Result<()> {
    let mut statement = db.prepare(&format!("{sql} ORDER BY 1,2,3"))?;
    let mut rows = statement.query(params_from_iter(args.iter()))?;
    let mut group = None;
    let mut durations = vec![];
    while let Some(row) = rows.next()? {
        let key = (row.get(0)?, row.get::<_, String>(1)?);
        if group.as_ref() != Some(&key)
            && let Some((number, name)) = group.replace(key)
        {
            each(number, name, &durations);
            durations.clear();
        }
        durations.push(row.get(2)?);
    }
    if let Some((number, name)) = group {
        each(number, name, &durations);
    }
    Ok(())
}
