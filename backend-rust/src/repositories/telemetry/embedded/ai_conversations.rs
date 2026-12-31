//! Conversations, which are all read to order them.

use super::grouped::{all, cut};
use crate::{
    db::telemetry,
    error::Result,
    models::ai_trace::{Conversation, Search, Thresholds},
    repositories::telemetry::grouped::Grouped,
};

pub fn page(
    db: &telemetry::Connection,
    conversations: &Grouped<Conversation>,
    search: &Search,
) -> Result<(Vec<Conversation>, usize, Thresholds)> {
    let all = all(conversations, db)?;
    let (count, thresholds) = (all.len(), thresholds(&all));
    Ok((cut(conversations, all, search), count, thresholds))
}

fn thresholds(conversations: &[Conversation]) -> Thresholds {
    let costs = conversations.iter().map(|c| c.total_cost);
    let turns = conversations.iter().map(|c| c.turns as f64);
    Thresholds {
        cost: percentile(costs.collect(), 0.95),
        turns: percentile(turns.collect(), 0.95),
    }
}

/// The value `q` of the way through `values`, between two of them where it falls there.
fn percentile(mut values: Vec<f64>, q: f64) -> f64 {
    values.sort_unstable_by(f64::total_cmp);
    let Some(last) = values.len().checked_sub(1) else {
        return 0.;
    };
    let position = last as f64 * q;
    let (low, high) = (
        values[position.floor() as usize],
        values[position.ceil() as usize],
    );
    low * (1. - position.fract()) + high * position.fract()
}

#[cfg(test)]
mod tests {
    use super::percentile;

    #[test]
    fn a_percentile_lies_between_two_values() {
        assert_eq!(percentile(vec![], 0.95), 0.);
        assert_eq!(percentile(vec![3., 1.], 0.5), 2.);
        assert_eq!(percentile(vec![7.], 0.95), 7.);
    }
}
