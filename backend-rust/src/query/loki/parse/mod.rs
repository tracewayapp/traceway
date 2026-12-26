//! Reads LogQL. A log query is read here as a whole. Of a metric query only the range aggregations
//! are, and promql-parser reads the PromQL around them.

mod filter;
mod log;
mod metric;

use super::{
    ast::{LogQuery, MetricQuery},
    lex::{Token, Word, lex},
};
use crate::{
    error::{Result, err},
    query::{lexical::refused, size},
};

pub enum Parsed {
    Log(LogQuery),
    Metric(MetricQuery),
}

pub fn parse(query: &str) -> Result<Parsed> {
    size::check(query)?;
    parse_as(query, false)
}

/// Parses the query of a widget or an objective, whose variables were replaced. It needs numbers,
/// so it must be a metric query.
pub fn parse_dashboard(query: &str) -> Result<MetricQuery> {
    match parse_as(query, true)? {
        Parsed::Metric(query) => Ok(query),
        Parsed::Log(_) => Err(err(
            400,
            "a widget charts numbers, so its query must be a metric query, such as sum(count_over_time({service_name=\"api\"}[$__auto]))",
        )),
    }
}

/// A query that is only a stream selector, or none of a blank text.
pub fn parse_selector(text: &str) -> Result<Option<LogQuery>> {
    if text.trim().is_empty() {
        return Ok(None);
    }
    size::check(text)?;
    let query = Parser::new(&lex(text)?, false).whole_log()?;
    if !query.stages.is_empty() {
        return Err(err(400, "expected a stream selector without a pipeline"));
    }
    Ok(Some(query))
}

fn parse_as(query: &str, dashboard: bool) -> Result<Parsed> {
    let tokens = lex(query)?;
    let mut parser = Parser::new(&tokens, dashboard);
    let is_log = tokens
        .iter()
        .find(|token| !token.is("("))
        .is_some_and(|token| token.is("{"));
    if is_log {
        parser.whole_log().map(Parsed::Log)
    } else {
        parser.metric(query).map(Parsed::Metric)
    }
}

const MAX_DEPTH: usize = 250;

struct Parser<'a> {
    tokens: &'a [Token<'a>],
    at: usize,
    depth: usize,
    /// Whether a value that still names a variable is a mistake.
    dashboard: bool,
}

impl<'a> Parser<'a> {
    fn new(tokens: &'a [Token<'a>], dashboard: bool) -> Self {
        Self {
            tokens,
            at: 0,
            depth: 0,
            dashboard,
        }
    }

    pub(super) fn deeper<T>(&mut self, f: impl FnOnce(&mut Self) -> Result<T>) -> Result<T> {
        if self.depth >= MAX_DEPTH {
            return Err(err(
                400,
                &format!("the query nests more than {MAX_DEPTH} operators and brackets"),
            ));
        }
        self.depth += 1;
        let result = f(self);
        self.depth -= 1;
        result
    }

    /// The word `ahead` of the next one. The end follows itself.
    fn peek_at(&self, ahead: usize) -> &'a Token<'a> {
        &self.tokens[(self.at + ahead).min(self.tokens.len() - 1)]
    }

    fn peek(&self) -> &'a Token<'a> {
        self.peek_at(0)
    }

    fn next(&mut self) -> &'a Token<'a> {
        let token = self.peek();
        self.at += 1;
        token
    }

    /// Takes the sign if it comes next.
    fn eat(&mut self, sign: &str) -> bool {
        let found = self.peek().is(sign);
        self.at += usize::from(found);
        found
    }

    /// Takes the word if it comes next.
    fn eat_name(&mut self, name: &str) -> bool {
        let found = self.peek().is_name(name);
        self.at += usize::from(found);
        found
    }

    fn expect(&mut self, sign: &str) -> Result<&'a Token<'a>> {
        let token = self.next();
        if token.is(sign) {
            Ok(token)
        } else {
            Err(unexpected(&format!("{sign:?}"), token))
        }
    }

    fn name(&mut self, what: &str) -> Result<(&'a str, &'a Token<'a>)> {
        let token = self.next();
        match token.word {
            Word::Name(name) => Ok((name, token)),
            _ => Err(unexpected(what, token)),
        }
    }

    fn text(&mut self, what: &str) -> Result<(&'a str, &'a Token<'a>)> {
        let token = self.next();
        match &token.word {
            Word::Text(text) => Ok((text, token)),
            _ => Err(unexpected(&format!("a string for {what}"), token)),
        }
    }

    fn number(&mut self, what: &str) -> Result<(&'a str, &'a Token<'a>)> {
        let token = self.next();
        match token.word {
            Word::Number(number) => Ok((number, token)),
            _ => Err(unexpected(what, token)),
        }
    }
}

fn unexpected(wanted: &str, token: &Token<'_>) -> crate::error::Error {
    refused(
        token.start,
        format!("expected {wanted}, found {}", token.word),
    )
}

#[cfg(test)]
mod tests;
