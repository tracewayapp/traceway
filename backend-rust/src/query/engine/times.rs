//! Which times a selector reads.

use std::time::{Duration, UNIX_EPOCH};

use chrono::DateTime;
use promql_parser::parser::{AtModifier, Expr, Offset, VectorSelector};

use crate::{
    error::{Result, invalid, validation},
    query::{Window, promql::extended, tree::children},
};

/// The longest range a selector may have: 731 days, in milliseconds.
const MAX_WIDTH: i64 = 731 * 86_400_000;

pub fn milliseconds(width: Duration) -> Result<i64> {
    let width = i64::try_from(width.as_millis()).ok();
    width
        .filter(|width| *width <= MAX_WIDTH)
        .ok_or_else(|| validation("range too long"))
}

/// The time a selector reads at when it is evaluated at `time`.
pub fn of_selector(selector: &VectorSelector, window: &Window, time: i64) -> Result<i64> {
    modified(&selector.at, &selector.offset, window, time)
}

pub fn modified(
    at: &Option<AtModifier>,
    offset: &Option<Offset>,
    window: &Window,
    time: i64,
) -> Result<i64> {
    let anchor = match at {
        None => time.into(),
        Some(AtModifier::Start) => window.start.into(),
        Some(AtModifier::End) => window.end.into(),
        Some(AtModifier::At(at)) => match at.duration_since(UNIX_EPOCH) {
            Ok(after) => after.as_millis() as i128,
            Err(before) => -(before.duration().as_millis() as i128),
        },
    };
    let shift = match offset {
        None => 0,
        Some(Offset::Pos(back)) => -(back.as_millis() as i128),
        Some(Offset::Neg(ahead)) => ahead.as_millis() as i128,
    };
    let time = i64::try_from(anchor + shift).ok();
    time.filter(|time| DateTime::from_timestamp_millis(*time).is_some())
        .ok_or_else(|| validation("invalid selector time"))
}

/// The times of all samples an expression reads when it is evaluated over the window. `None` when
/// it has no selector.
pub fn read(expr: &Expr, window: &Window) -> Result<Option<(i64, i64)>> {
    let mut reach = Reach { window, read: None };
    reach.visit(expr, (window.start, window.end))?;
    Ok(reach.read)
}

struct Reach<'a> {
    window: &'a Window,
    read: Option<(i64, i64)>,
}

impl Reach<'_> {
    /// Adds what `expr` reads when it is evaluated from `start` to `end`. Wherever they stand,
    /// `@ start()` and `@ end()` are those of the window.
    fn visit(&mut self, expr: &Expr, (start, end): (i64, i64)) -> Result<()> {
        let times = (start, end);
        let lookback = self.window.lookback;
        match expr {
            Expr::VectorSelector(selector) => self.add(selector, times, lookback, 0),
            Expr::MatrixSelector(matrix) => {
                self.add(&matrix.vs, times, milliseconds(matrix.range)?, 0)
            }
            Expr::Extension(_) => {
                let extended = extended(expr).ok_or_else(invalid)?;
                let back = milliseconds(extended.selector.range)? + lookback;
                let ahead = if extended.smooth { lookback } else { 0 };
                self.add(&extended.selector.vs, times, back, ahead)
            }
            Expr::Subquery(subquery) => {
                let width = milliseconds(subquery.range)?;
                let at = |time| modified(&subquery.at, &subquery.offset, self.window, time);
                let times = (at(start)? - width, at(end)?);
                self.visit(&subquery.expr, times)
            }
            _ => children(expr)
                .into_iter()
                .try_for_each(|child| self.visit(child, times)),
        }
    }

    fn add(
        &mut self,
        selector: &VectorSelector,
        (start, end): (i64, i64),
        back: i64,
        ahead: i64,
    ) -> Result<()> {
        let start = of_selector(selector, self.window, start)?;
        let start = start.checked_sub(back).ok_or_else(invalid)?;
        let end = of_selector(selector, self.window, end)? + ahead;
        let (first, last) = self.read.unwrap_or((start, end));
        self.read = Some((first.min(start), last.max(end)));
        Ok(())
    }
}
