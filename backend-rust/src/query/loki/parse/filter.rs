//! Label filters: comparisons joined with `and`, `or`, commas and parentheses.

use promql_parser::label::{MatchOp, Matcher};

use super::{Parser, log::is_comparison, unexpected};
use crate::{
    error::Result,
    query::{
        lexical::refused,
        loki::{
            ast::{Comparison, LabelFilter, Unit},
            lex::Word,
        },
    },
};

fn joined(mut filters: Vec<LabelFilter>, join: fn(Vec<LabelFilter>) -> LabelFilter) -> LabelFilter {
    match filters.pop() {
        Some(only) if filters.is_empty() => only,
        last => {
            filters.extend(last);
            join(filters)
        }
    }
}

impl Parser<'_> {
    pub(super) fn label_filter(&mut self) -> Result<LabelFilter> {
        let mut any = vec![self.every_filter()?];
        while self.eat_name("or") {
            any.push(self.every_filter()?);
        }
        Ok(joined(any, LabelFilter::Any))
    }

    /// Filters joined with `and`, a comma or nothing, which all bind tighter than `or`.
    fn every_filter(&mut self) -> Result<LabelFilter> {
        let mut all = vec![self.one_filter()?];
        while self.eat_name("and") || self.eat(",") || self.at_comparison() {
            all.push(self.one_filter()?);
        }
        Ok(joined(all, LabelFilter::All))
    }

    fn one_filter(&mut self) -> Result<LabelFilter> {
        if self.eat("(") {
            let filter = self.deeper(Self::label_filter)?;
            self.expect(")")?;
            return Ok(filter);
        }
        let (label, _) = self.name("a label filter")?;
        let (sign, value) = (self.peek(), self.peek_at(1));
        let op = match sign.word {
            Word::Sign(op) if is_comparison(sign) => op,
            _ => return Err(unexpected(&format!("a comparison after {label}"), sign)),
        };
        if value.is_name("ip") {
            return Err(refused(
                value.start,
                "the ip() label filter is not supported",
            ));
        }
        let comparison = match op {
            "=" | "==" => Some(Comparison::Equal),
            "!=" => Some(Comparison::NotEqual),
            "<" => Some(Comparison::Less),
            "<=" => Some(Comparison::LessOrEqual),
            ">" => Some(Comparison::Greater),
            ">=" => Some(Comparison::GreaterOrEqual),
            _ => None,
        };
        if let Word::Text(text) = &value.word {
            if op.starts_with(['<', '>']) {
                return Err(refused(
                    sign.start,
                    format!("{op} compares numbers, durations or sizes, not the string {text:?}"),
                ));
            }
            return if op == "==" {
                self.next();
                let (value, _) = self.value("the label value")?;
                Ok(LabelFilter::Text(Matcher::new(
                    MatchOp::Equal,
                    label,
                    value,
                )))
            } else {
                self.matcher_of(label).map(LabelFilter::Text)
            };
        }
        self.next();
        let negative = self.eat("-");
        let (text, token) = self.number(&format!("a value after {label} {op}"))?;
        let Some(comparison) = comparison else {
            return Err(refused(sign.start, format!("{op} needs a string")));
        };
        let read = [Unit::Number, Unit::Duration, Unit::Bytes]
            .into_iter()
            .find_map(|unit| Some((unit, unit.read(text).ok()?)));
        let (unit, value) = read.ok_or_else(|| {
            refused(
                token.start,
                format!("{text:?} is not a number, a duration or a size"),
            )
        })?;
        Ok(LabelFilter::Number {
            label: label.to_owned(),
            comparison,
            unit,
            value: if negative { -value } else { value },
        })
    }
}
