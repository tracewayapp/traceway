//! Reads TraceQL: the pipeline of a query and the spansets and scalars in it.

mod expr;
mod metrics;

#[cfg(test)]
mod tests;

use super::{
    ast::{
        Aggregate, Attribute, Expr, Filter, Intrinsic, Keep, Pipeline, Query, Relation, Scalar,
        Source, Spanset, Stage,
    },
    lex::{Kind, Token, lex},
    operators::{Arithmetic, Comparison},
    value::Value,
};
use crate::{
    error::{Error, Result, err},
    query::{lexical::refused, size},
};

const RANKS: [&str; 2] = ["topk", "bottomk"];
const MAX_DEPTH: usize = 250;

/// Reads a query, and refuses what cannot be evaluated.
pub fn parse(query: &str) -> Result<Query> {
    size::check(query)?;
    let tokens = lex(query)?;
    if tokens.len() == 1 {
        return Err(err(400, "the query is empty"));
    }
    Parser {
        tokens,
        at: 0,
        depth: 0,
    }
    .query()
}

struct Parser<'a> {
    tokens: Vec<Token<'a>>,
    at: usize,
    depth: usize,
}

fn unexpected(token: &Token<'_>, wanted: &str) -> Error {
    refused(token.start, format!("expected {wanted}, found {token}"))
}

impl<'a> Parser<'a> {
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

    pub(super) fn check_chain(&self, count: usize) -> Result<()> {
        if self.depth + count > MAX_DEPTH {
            return Err(err(
                400,
                &format!("the query nests more than {MAX_DEPTH} operators and brackets"),
            ));
        }
        Ok(())
    }

    fn peek(&self) -> &Token<'a> {
        &self.tokens[self.at]
    }

    fn next(&mut self) -> Token<'a> {
        let token = self.peek().clone();
        if token.kind != Kind::End {
            self.at += 1;
        }
        token
    }

    /// Moves past the sign when it is next.
    fn take(&mut self, sign: &str) -> bool {
        let found = self.peek().is(sign);
        self.at += usize::from(found);
        found
    }

    fn take_word(&mut self, word: &str) -> bool {
        let found = self.peek().is_word(word);
        self.at += usize::from(found);
        found
    }

    /// Moves past a sign that is next and that `read` knows, for what it reads.
    fn take_as<T>(&mut self, read: impl Fn(&str) -> Option<T>) -> Option<T> {
        let token = self.peek();
        let found = (token.kind == Kind::Sign).then(|| read(token.text))??;
        self.at += 1;
        Some(found)
    }

    fn expect(&mut self, sign: &str) -> Result<()> {
        if self.take(sign) {
            return Ok(());
        }
        Err(unexpected(self.peek(), &format!("{sign:?}")))
    }

    /// Whether a pipe and one of the words are next.
    fn is_piped_into(&self, words: &[&str]) -> bool {
        let word = self.tokens.get(self.at + 1);
        let word = word.filter(|word| word.kind == Kind::Word);
        self.peek().is("|") && word.is_some_and(|word| words.contains(&word.text))
    }

    fn query(mut self) -> Result<Query> {
        let pipeline = self.pipeline()?;
        let metrics = if self.is_piped_into(&metrics::FUNCTIONS) {
            self.at += 1;
            Some(self.metrics()?)
        } else {
            None
        };
        let rank = match &metrics {
            Some(metrics) if self.is_piped_into(&RANKS) => {
                self.at += 1;
                Some(self.rank(metrics)?)
            }
            _ => None,
        };
        if self.take_word("with") {
            self.skip_hints()?;
        }
        if self.peek().kind != Kind::End {
            return Err(refused(
                self.peek().start,
                format!("unexpected {}", self.peek()),
            ));
        }
        Ok(Query {
            pipeline,
            metrics,
            rank,
            tags: Default::default(),
        })
    }

    /// Skips `(name=value, ...)`, which advises Tempo on how to run the query.
    fn skip_hints(&mut self) -> Result<()> {
        self.expect("(")?;
        while !self.peek().is(")") {
            let name = self.next();
            if name.kind != Kind::Word {
                return Err(unexpected(&name, "the name of a hint"));
            }
            self.expect("=")?;
            let value = self.next();
            if matches!(value.kind, Kind::End | Kind::Sign) {
                return Err(unexpected(&value, "the value of a hint"));
            }
            if !self.take(",") {
                break;
            }
        }
        self.expect(")")
    }

    fn is_at_end_of_pipeline(&self) -> bool {
        let token = self.peek();
        token.kind == Kind::End
            || token.is(")")
            || token.is_word("with")
            || self.is_piped_into(&metrics::FUNCTIONS)
            || self.is_piped_into(&RANKS)
    }

    fn pipeline(&mut self) -> Result<Pipeline> {
        if !self.is_at_spanset() {
            return Err(refused(
                self.peek().start,
                "a query starts with a spanset filter such as { }",
            ));
        }
        let mut stages = vec![self.stage()?];
        while !self.is_at_end_of_pipeline() {
            self.expect("|")?;
            stages.push(self.stage()?);
        }
        Ok(Pipeline { stages })
    }

    fn stage(&mut self) -> Result<Stage> {
        if self.take_word("by") {
            self.expect("(")?;
            let key = self.expr()?;
            self.expect(")")?;
            return Ok(Stage::Group(key));
        }
        if self.take_word("select") {
            self.attributes()?;
            return Ok(Stage::Select);
        }
        if self.take_word("coalesce") {
            self.expect("(")?;
            self.expect(")")?;
            return Ok(Stage::Coalesce);
        }
        if self.is_at_spanset() {
            return self.spanset().map(Stage::Spanset);
        }
        let left = self.scalar()?;
        let comparison = self
            .take_as(Comparison::of)
            .ok_or_else(|| unexpected(self.peek(), "a comparison after the aggregate"))?;
        Ok(Stage::Compare(comparison, left, self.scalar()?))
    }

    fn is_at_spanset(&self) -> bool {
        let mut inside = self.tokens[self.at..]
            .iter()
            .skip_while(|token| token.is("("));
        inside.next().is_some_and(|token| token.is("{"))
    }

    /// Spansets joined with `&&` and `||`, which bind alike, as they do in Tempo.
    fn spanset(&mut self) -> Result<Spanset> {
        let mut left = self.related_spansets()?;
        let mut count = 0;
        loop {
            let join = if self.take("&&") {
                Spanset::And
            } else if self.take("||") {
                Spanset::Or
            } else {
                return Ok(left);
            };
            count += 1;
            self.check_chain(count)?;
            left = join(left.into(), self.related_spansets()?.into());
        }
    }

    fn related_spansets(&mut self) -> Result<Spanset> {
        let mut from = self.single_spanset()?;
        let mut count = 0;
        while let Some((keep, relation)) = self.take_as(relation) {
            count += 1;
            self.check_chain(count)?;
            from = Spanset::Related {
                relation,
                keep,
                from: from.into(),
                to: self.single_spanset()?.into(),
            };
        }
        Ok(from)
    }

    fn single_spanset(&mut self) -> Result<Spanset> {
        if self.peek().is("{") {
            return self.filter().map(Spanset::Filter);
        }
        if !self.take("(") {
            return Err(unexpected(self.peek(), "a spanset filter { ... }"));
        }
        let mut pipeline = self.deeper(Self::pipeline)?;
        self.expect(")")?;
        // Parentheses around a spanset alone only group it.
        Ok(match pipeline.stages.pop() {
            Some(Stage::Spanset(spanset)) if pipeline.stages.is_empty() => spanset,
            last => {
                pipeline.stages.extend(last);
                Spanset::Pipeline(pipeline)
            }
        })
    }

    fn filter(&mut self) -> Result<Filter> {
        self.expect("{")?;
        if self.take("}") {
            return Ok(Filter::default());
        }
        let condition = self.expr()?;
        self.expect("}")?;
        let (mut events, mut links) = (false, false);
        condition.visit_attributes(&mut |attribute| {
            events |= attribute.is_of_event();
            links |= attribute.is_of_link();
        });
        Ok(Filter {
            condition: Some(condition),
            events,
            links,
        })
    }

    fn scalar(&mut self) -> Result<Scalar> {
        let mut left = self.scalar_product()?;
        while let Some(sign) = self.take_as(sum) {
            left = Scalar::Compute(sign, left.into(), self.scalar_product()?.into());
        }
        Ok(left)
    }

    fn scalar_product(&mut self) -> Result<Scalar> {
        let mut left = self.scalar_term()?;
        while let Some(sign) = self.take_as(|sign| product(sign).filter(|_| sign != "%")) {
            left = Scalar::Compute(sign, left.into(), self.scalar_term()?.into());
        }
        Ok(left)
    }

    fn scalar_term(&mut self) -> Result<Scalar> {
        if self.take("(") {
            let inner = self.scalar()?;
            self.expect(")")?;
            return Ok(inner);
        }
        if self.take("-") {
            if self.peek().kind == Kind::Smallest {
                self.at += 1;
                return Ok(Scalar::Literal(Value::Integer(i64::MIN)));
            }
            return Ok(Scalar::Negate(self.scalar_term()?.into()));
        }
        let token = self.next();
        let aggregate = match (&token.kind, token.text) {
            (Kind::Word, "count") => {
                self.expect("(")?;
                self.expect(")")?;
                return Ok(Scalar::Count);
            }
            (Kind::Word, "avg") => Aggregate::Average,
            (Kind::Word, "min") => Aggregate::Minimum,
            (Kind::Word, "max") => Aggregate::Maximum,
            (Kind::Word, "sum") => Aggregate::Sum,
            _ => {
                return number(&token).map(Scalar::Literal).ok_or_else(|| {
                    unexpected(
                        &token,
                        "a spanset filter, an aggregate such as count() or avg(duration), by(), select() or coalesce()",
                    )
                });
            }
        };
        self.expect("(")?;
        let value = self.expr()?;
        self.expect(")")?;
        Ok(Scalar::Aggregate(aggregate, value))
    }

    /// Attributes in parentheses.
    fn attributes(&mut self) -> Result<Vec<Attribute>> {
        self.expect("(")?;
        let mut attributes = vec![self.attribute()?];
        while self.take(",") {
            attributes.push(self.attribute()?);
        }
        self.expect(")")?;
        Ok(attributes)
    }

    fn attribute(&mut self) -> Result<Attribute> {
        let token = self.next();
        attribute(&token).ok_or_else(|| {
            unexpected(
                &token,
                "an attribute, such as duration or span.http.response.body.size",
            )
        })
    }
}

fn attribute(token: &Token<'_>) -> Option<Attribute> {
    match &token.kind {
        Kind::Attribute(attribute) => Some(attribute.clone()),
        Kind::Word => Intrinsic::named(None, token.text).map(|intrinsic| Attribute {
            source: Source::Intrinsic(intrinsic),
            text: token.text.to_owned(),
        }),
        _ => None,
    }
}

fn number(token: &Token<'_>) -> Option<Value> {
    match token.kind {
        Kind::Integer(number) => Some(Value::Integer(number)),
        Kind::Float(number) => Some(Value::Float(number)),
        Kind::Duration(duration) => Some(Value::Duration(duration)),
        _ => None,
    }
}

fn relation(sign: &str) -> Option<(Keep, Relation)> {
    let (keep, relation) = match sign.as_bytes() {
        [b'!', ..] => (Keep::Unrelated, &sign[1..]),
        [b'&', ..] => (Keep::Both, &sign[1..]),
        _ => (Keep::Related, sign),
    };
    let relation = match relation {
        ">" => Relation::Child,
        ">>" => Relation::Descendant,
        "<" => Relation::Parent,
        "<<" => Relation::Ancestor,
        "~" => Relation::Sibling,
        _ => return None,
    };
    Some((keep, relation))
}

fn sum(sign: &str) -> Option<Arithmetic> {
    Arithmetic::of(sign).filter(|sign| matches!(sign, Arithmetic::Add | Arithmetic::Subtract))
}

fn product(sign: &str) -> Option<Arithmetic> {
    use Arithmetic::{Divide, Multiply, Remainder};
    Arithmetic::of(sign).filter(|sign| matches!(sign, Multiply | Divide | Remainder))
}

/// A trace id as spans store it.
fn trace_id(written: &str) -> String {
    written.trim().replace('-', "").to_lowercase()
}

/// `expr` with the trace id it may be compared with written as spans store it, for both SQL and the
/// evaluator.
fn with_stored_trace_id(left: &Expr, right: Expr) -> Expr {
    match (left, right) {
        (Expr::Attribute(attribute), Expr::Literal(Value::Text(id)))
            if attribute.source == Source::Intrinsic(Intrinsic::TraceId) =>
        {
            Expr::Literal(Value::Text(trace_id(&id)))
        }
        (_, right) => right,
    }
}
