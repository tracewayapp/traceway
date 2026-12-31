//! Expressions over one span.

use super::{Parser, attribute, number, product, sum, unexpected, with_stored_trace_id};
use crate::{
    error::Result,
    query::{
        lexical::refused,
        re2,
        trace::{
            ast::Expr,
            lex::Kind,
            operators::{Arithmetic, Comparison},
            value::Value,
        },
    },
};

impl Parser<'_> {
    /// Comparisons joined with `&&` and `||`, which bind alike, as they do in Tempo.
    pub(super) fn expr(&mut self) -> Result<Expr> {
        let mut left = self.comparison()?;
        let mut count = 0;
        loop {
            let join = if self.take("&&") {
                Expr::And
            } else if self.take("||") {
                Expr::Or
            } else {
                return Ok(left);
            };
            count += 1;
            self.check_chain(count)?;
            left = join(left.into(), self.comparison()?.into());
        }
    }

    fn comparison(&mut self) -> Result<Expr> {
        let left = self.additive()?;
        if self.peek().is("=~") || self.peek().is("!~") {
            return self.pattern(left);
        }
        let Some(comparison) = self.take_as(Comparison::of) else {
            return Ok(left);
        };
        let right = self.additive()?;
        if !comparison.is_equality() {
            return Ok(Expr::Compare(comparison, left.into(), right.into()));
        }
        let right = with_stored_trace_id(&left, right);
        let left = with_stored_trace_id(&right, left);
        Ok(Expr::Compare(comparison, left.into(), right.into()))
    }

    fn pattern(&mut self, value: Expr) -> Result<Expr> {
        let sign = self.next();
        let pattern = self.next();
        let Kind::Text(pattern) = &pattern.kind else {
            return Err(refused(
                pattern.start,
                format!(
                    "{} takes a string regular expression on its right",
                    sign.text
                ),
            ));
        };
        let regex = re2::matcher(pattern).map_err(|reason| refused(sign.start, reason))?;
        Ok(Expr::Match {
            value: value.into(),
            pattern: regex,
            negate: sign.is("!~"),
        })
    }

    fn additive(&mut self) -> Result<Expr> {
        let mut left = self.multiplicative()?;
        let mut count = 0;
        while let Some(sign) = self.take_as(sum) {
            count += 1;
            self.check_chain(count)?;
            left = Expr::Compute(sign, left.into(), self.multiplicative()?.into());
        }
        Ok(left)
    }

    fn multiplicative(&mut self) -> Result<Expr> {
        let mut left = self.power()?;
        let mut count = 0;
        while let Some(sign) = self.take_as(product) {
            count += 1;
            self.check_chain(count)?;
            left = Expr::Compute(sign, left.into(), self.power()?.into());
        }
        Ok(left)
    }

    fn power(&mut self) -> Result<Expr> {
        let base = self.unary()?;
        if !self.take("^") {
            return Ok(base);
        }
        let exponent = self.deeper(Self::power)?;
        Ok(Expr::Compute(
            Arithmetic::Power,
            base.into(),
            exponent.into(),
        ))
    }

    fn unary(&mut self) -> Result<Expr> {
        if self.take("!") {
            return Ok(Expr::Not(self.deeper(Self::unary)?.into()));
        }
        let start = self.peek().start;
        if !self.take("-") {
            return self.operand();
        }
        if self.peek().kind == Kind::Smallest {
            self.at += 1;
            return Ok(Expr::Literal(Value::Integer(i64::MIN)));
        }
        let out_of_range = || refused(start, "integer out of range");
        // SQL can only compare with a literal, so a negative number has to be one.
        Ok(match self.deeper(Self::unary)? {
            Expr::Literal(Value::Integer(number)) => {
                let number = number.checked_neg().ok_or_else(out_of_range)?;
                Expr::Literal(Value::Integer(number))
            }
            Expr::Literal(Value::Duration(duration)) => {
                let duration = duration.checked_neg().ok_or_else(out_of_range)?;
                Expr::Literal(Value::Duration(duration))
            }
            Expr::Literal(Value::Float(number)) => Expr::Literal(Value::Float(-number)),
            inner => Expr::Negate(inner.into()),
        })
    }

    fn operand(&mut self) -> Result<Expr> {
        if self.take("(") {
            let inner = self.deeper(Self::expr)?;
            self.expect(")")?;
            return Ok(inner);
        }
        let token = self.next();
        if let Some(attribute) = attribute(&token) {
            return Ok(Expr::Attribute(attribute));
        }
        if let Some(number) = number(&token) {
            return Ok(Expr::Literal(number));
        }
        match token.kind {
            Kind::Text(text) => Ok(Expr::Literal(Value::Text(text))),
            Kind::Word => Value::keyword(token.text).map(Expr::Literal).ok_or_else(|| {
                let word = token.text;
                refused(
                    token.start,
                    format!(
                        "unknown identifier {word}; an attribute is written with its scope, such as span.{word} or .{word}"
                    ),
                )
            }),
            Kind::Smallest => Err(refused(
                token.start,
                format!("integer {token} out of range"),
            )),
            _ => Err(unexpected(&token, "a value or an attribute")),
        }
    }
}
