//! Metrics functions and what follows them.

use super::{Parser, unexpected};
use crate::{
    error::Result,
    query::{
        lexical::refused,
        trace::{
            ast::{Attribute, Function, Metrics, Rank, Selection},
            lex::{Kind, Token},
        },
    },
};

pub const FUNCTIONS: [&str; 9] = [
    "rate",
    "count_over_time",
    "min_over_time",
    "max_over_time",
    "avg_over_time",
    "sum_over_time",
    "quantile_over_time",
    "histogram_over_time",
    "compare",
];
const DEFAULT_TOP: usize = 10;

/// Refuses attributes a span has several of.
fn check_single(attribute: &Attribute, at: &Token<'_>) -> Result<()> {
    if attribute.is_of_event() || attribute.is_of_link() {
        let text = &attribute.text;
        return Err(refused(
            at.start,
            format!("metrics cannot use {text}, since a span has several events and links"),
        ));
    }
    Ok(())
}

impl Parser<'_> {
    pub(super) fn metrics(&mut self) -> Result<Metrics> {
        let name = self.next();
        self.expect("(")?;
        let function = match name.text {
            "rate" => Function::Rate,
            "count_over_time" => Function::Count,
            "min_over_time" => Function::Minimum(self.measured()?),
            "max_over_time" => Function::Maximum(self.measured()?),
            "avg_over_time" => Function::Average(self.measured()?),
            "sum_over_time" => Function::Sum(self.measured()?),
            "histogram_over_time" => Function::Histogram(self.measured()?),
            "quantile_over_time" => Function::Quantiles(self.measured()?, self.quantiles()?),
            "compare" => Function::Compare(self.selection()?),
            _ => return Err(unexpected(&name, "a metrics function")),
        };
        self.expect(")")?;
        let by = self.peek().clone();
        if !self.take_word("by") {
            return Ok(Metrics {
                function,
                by: vec![],
            });
        }
        if matches!(function, Function::Compare(_)) {
            return Err(refused(
                by.start,
                "compare groups by every attribute itself and takes no by()",
            ));
        }
        let groups = self.attributes()?;
        for (i, group) in groups.iter().enumerate() {
            check_single(group, &by)?;
            if groups[..i].contains(group) {
                return Err(refused(
                    by.start,
                    format!("duplicate grouping attribute {}", group.text),
                ));
            }
        }
        Ok(Metrics {
            function,
            by: groups,
        })
    }

    fn measured(&mut self) -> Result<Attribute> {
        let token = self.peek().clone();
        let attribute = self.attribute()?;
        check_single(&attribute, &token)?;
        Ok(attribute)
    }

    fn quantiles(&mut self) -> Result<Vec<f64>> {
        let mut quantiles = vec![];
        while self.take(",") {
            let token = self.next();
            let quantile = match token.kind {
                Kind::Float(number) => Some(number),
                Kind::Integer(number) => Some(number as f64),
                _ => None,
            };
            let quantile = quantile
                .filter(|quantile| (0. ..=1.).contains(quantile))
                .ok_or_else(|| unexpected(&token, "a quantile between 0 and 1"))?;
            if !quantiles.contains(&quantile) {
                quantiles.push(quantile);
            }
        }
        if quantiles.is_empty() {
            return Err(refused(
                self.peek().start,
                "quantile_over_time takes at least one quantile, such as quantile_over_time(duration, .9)",
            ));
        }
        Ok(quantiles)
    }

    /// The spans `compare` selects, how many values it keeps and when the spans start.
    fn selection(&mut self) -> Result<Selection> {
        let filter = self.filter()?;
        let start = self.peek().start;
        let mut numbers = vec![];
        while self.take(",") {
            match self.next() {
                Token {
                    kind: Kind::Integer(number),
                    ..
                } => numbers.push(number),
                other => return Err(unexpected(&other, "a whole number")),
            }
        }
        let (top, window) = match numbers[..] {
            [] => (None, None),
            [top] => (Some(top), None),
            [top, start, end] if start <= end => (Some(top), Some((start, end))),
            _ => {
                return Err(refused(
                    start,
                    "compare takes a filter, then optionally the number of values to keep per attribute, then optionally a start and a later end in Unix nanoseconds",
                ));
            }
        };
        let top = match top {
            None => DEFAULT_TOP,
            Some(top @ 1..=1000) => top as usize,
            Some(_) => {
                return Err(refused(
                    start,
                    "the number of values to keep is between 1 and 1000",
                ));
            }
        };
        Ok(Selection {
            filter,
            top,
            window,
        })
    }

    pub(super) fn rank(&mut self, ranked: &Metrics) -> Result<Rank> {
        let name = self.next();
        if matches!(ranked.function, Function::Compare(_)) {
            return Err(refused(
                name.start,
                format!(
                    "compare() keeps its own top values per attribute and takes no {}",
                    name.text
                ),
            ));
        }
        self.expect("(")?;
        let count = self.next();
        let Kind::Integer(number @ 1..) = count.kind else {
            return Err(refused(
                count.start,
                format!("{} takes a positive whole number", name.text),
            ));
        };
        self.expect(")")?;
        Ok(Rank {
            highest: name.text == "topk",
            count: usize::try_from(number).unwrap_or(usize::MAX),
        })
    }
}
