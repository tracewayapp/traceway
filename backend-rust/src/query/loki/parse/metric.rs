//! Metric queries: the range aggregations and what may stand around them.

use promql_parser::parser::{AggregateExpr, Expr, value::ValueType};

use super::{Parser, unexpected};
use crate::{
    error::{Result, err},
    query::{
        lexical::refused,
        loki::{
            MAX_RANGE,
            ast::{
                Grouping, MetricQuery, RangeAggregation, RangeFunction, placeholder,
                placeholder_index,
            },
            lex::Word,
        },
        promql, units,
    },
};

const MISPLACED: &str = "a stream selector can only appear in a log query or inside a range aggregation such as count_over_time({...}[5m])";

impl Parser<'_> {
    /// Reads the range aggregations of the query, and the rest as PromQL over their placeholders.
    pub(super) fn metric(&mut self, query: &str) -> Result<MetricQuery> {
        let mut ranges = vec![];
        let mut around = String::new();
        let mut copied = 0;
        while self.peek().word != Word::End {
            let token = self.next();
            if token.is("{") {
                return Err(refused(token.start, MISPLACED));
            }
            let Word::Name(name) = token.word else {
                continue;
            };
            if placeholder_index(name).is_some() {
                return Err(refused(token.start, "reserved selector name"));
            }
            if !self.peek().is("(") {
                continue;
            }
            if name == "rate_counter" {
                return Err(refused(
                    token.start,
                    "rate_counter is not supported; use rate or sum_over_time",
                ));
            }
            if let Some(function) = RangeFunction::named(name) {
                let range = self.range(function)?;
                check(&range, name).map_err(|reason| refused(token.start, reason))?;
                around += &query[copied..token.start];
                around += &placeholder(ranges.len());
                copied = self.tokens[self.at - 1].end;
                ranges.push(range);
            }
        }
        around += &query[copied..];
        let expr = promql::parse(&around).map_err(|e| {
            if ranges.is_empty() {
                return e;
            }
            err(
                400,
                &format!(
                    "{} (in the query with its range aggregations read as {around})",
                    e.message()
                ),
            )
        })?;
        if !matches!(expr.value_type(), ValueType::Vector | ValueType::Scalar) {
            return Err(err(400, "a metric query must return numbers"));
        }
        check_around(&expr)?;
        Ok(MetricQuery { expr, ranges })
    }

    fn range(&mut self, mut function: RangeFunction) -> Result<RangeAggregation> {
        self.expect("(")?;
        if let RangeFunction::Quantile(rank) = &mut function {
            let (text, token) = self.number("the quantile first")?;
            *rank = units::number(text)
                .ok_or_else(|| refused(token.start, format!("invalid quantile {text:?}")))?;
            self.expect(",")?;
        }
        let query = self.log(true)?;
        self.expect("[")?;
        let (text, token) = self.number("a range such as 5m")?;
        let range = units::duration(text)
            .filter(|range| *range > 0)
            .ok_or_else(|| refused(token.start, format!("invalid range {text:?}")))?;
        self.expect("]")?;
        let mut offset = 0;
        if self.eat_name("offset") {
            let negative = self.eat("-");
            let (text, token) = self.number("an offset such as 1h")?;
            offset = units::duration(text)
                .ok_or_else(|| refused(token.start, format!("invalid offset {text:?}")))?;
            if negative {
                offset = -offset;
            }
        }
        self.expect(")")?;
        let grouping = if self.eat_name("by") {
            Some(Grouping::By(self.labels()?))
        } else if self.eat_name("without") {
            Some(Grouping::Without(self.labels()?))
        } else {
            None
        };
        Ok(RangeAggregation {
            function,
            query,
            range,
            offset,
            grouping,
        })
    }

    fn labels(&mut self) -> Result<Vec<String>> {
        self.expect("(")?;
        let mut labels: Vec<String> = vec![];
        while !self.eat(")") {
            let token = self.next();
            let name = match &token.word {
                Word::Name(name) => (*name).to_owned(),
                Word::Text(name) => name.clone(),
                _ => return Err(unexpected("a label name", token)),
            };
            if labels.contains(&name) {
                return Err(refused(
                    token.start,
                    format!("duplicate grouping label {name:?}"),
                ));
            }
            labels.push(name);
            if !self.peek().is(")") {
                self.expect(",")?;
            }
        }
        Ok(labels)
    }
}

fn check(aggregation: &RangeAggregation, name: &str) -> std::result::Result<(), String> {
    let unwrapped = aggregation.query.unwrapped().is_some();
    match aggregation.function.unwraps() {
        Some(true) if !unwrapped => {
            return Err(format!(
                "{name} needs an unwrapped value, as in {name}({{...}} | unwrap latency [5m])"
            ));
        }
        Some(false) if unwrapped => {
            return Err(format!(
                "{name} counts lines and cannot take an unwrapped value"
            ));
        }
        _ => {}
    }
    if let RangeFunction::Quantile(rank) = aggregation.function
        && !(0.0..=1.0).contains(&rank)
    {
        return Err("the quantile must be between 0 and 1".into());
    }
    let reach = aggregation.offset.checked_abs();
    if reach.is_none_or(|offset| aggregation.range > MAX_RANGE.saturating_sub(offset)) {
        return Err(format!(
            "the range and offset of {name} exceed the limit; a query may read at most {}",
            units::duration_text(MAX_RANGE)
        ));
    }
    if aggregation.grouping.is_some() && !unwrapped && aggregation.function != RangeFunction::Absent
    {
        return Err(
            "grouping is only allowed on range aggregations of unwrapped values; group with sum by (...) instead"
                .into(),
        );
    }
    Ok(())
}

/// Refuses PromQL that reads anything but the range aggregations.
fn check_around(expr: &Expr) -> Result<()> {
    match expr {
        Expr::VectorSelector(selector) => {
            let name = selector.name.as_deref().unwrap_or_default();
            if placeholder_index(name).is_none()
                || !(selector.matchers.matchers.is_empty()
                    && selector.matchers.or_matchers.is_empty())
            {
                return Err(err(
                    400,
                    &format!(
                        "{expr} is not a LogQL expression; select logs with a range aggregation such as count_over_time({{service_name=\"api\"}}[5m])"
                    ),
                ));
            }
            if selector.offset.is_some() || selector.at.is_some() {
                return Err(err(
                    400,
                    "offset and @ go inside a range aggregation, as in count_over_time({...}[5m] offset 1h)",
                ));
            }
            Ok(())
        }
        Expr::MatrixSelector(_) | Expr::Extension(_) => {
            Err(err(400, &format!("{expr} is not a LogQL expression")))
        }
        Expr::Subquery(_) => Err(err(400, "subqueries are not supported in LogQL")),
        Expr::Aggregate(aggregate) => {
            if let Some(name) = duplicate(aggregate) {
                return Err(err(400, &format!("duplicate grouping label {name:?}")));
            }
            check_around(&aggregate.expr)?;
            aggregate.param.as_deref().map_or(Ok(()), check_around)
        }
        Expr::Binary(binary) => {
            check_around(&binary.lhs)?;
            check_around(&binary.rhs)
        }
        Expr::Call(call) => call.args.args.iter().try_for_each(|arg| check_around(arg)),
        Expr::Paren(paren) => check_around(&paren.expr),
        Expr::Unary(unary) => check_around(&unary.expr),
        Expr::NumberLiteral(_) | Expr::StringLiteral(_) => Ok(()),
    }
}

fn duplicate(aggregate: &AggregateExpr) -> Option<&String> {
    let names = &aggregate.modifier.as_ref()?.labels().labels;
    let mut seen = names.iter().enumerate();
    seen.find(|(i, name)| names[..*i].contains(name))
        .map(|(_, name)| name)
}
