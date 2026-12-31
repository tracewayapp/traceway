//! Changes a query before it is evaluated.

use std::mem;

use promql_parser::{
    label::{MatchOp, Matcher},
    parser::{Call, Expr, NumberLiteral, UnaryExpr},
};

use super::eval::bare;
use crate::{
    query::TagFilters,
    query::{promql::extended, tree::children_mut},
};

/// Adds the tags to every selector.
pub fn restrict(expr: &mut Expr, tags: &TagFilters) {
    let tags = tags.iter();
    let matchers: Vec<_> = tags
        .map(|(tag, value)| Matcher::new(MatchOp::Equal, tag, value))
        .collect();
    if !matchers.is_empty() {
        add_matchers(expr, &matchers);
    }
}

fn add_matchers(expr: &mut Expr, added: &[Matcher]) {
    let extended = extended(expr).cloned();
    match expr {
        Expr::VectorSelector(selector) => selector.matchers.matchers.extend_from_slice(added),
        Expr::MatrixSelector(matrix) => matrix.vs.matchers.matchers.extend_from_slice(added),
        Expr::Extension(_) => {
            if let Some(mut extended) = extended {
                let selector = &mut extended.selector.vs;
                selector.matchers.matchers.extend_from_slice(added);
                *expr = extended.into_expr();
            }
        }
        _ => {
            for child in children_mut(expr) {
                add_matchers(child, added);
            }
        }
    }
}

/// `max_over_time((-e)[r:s])` is `-min_over_time(e[r:s])`. Written so, its selectors read the
/// minimum of each rollup bucket, rather than the maximum that is then negated.
pub fn flip_negated_extremes(expr: &mut Expr) {
    for child in children_mut(expr) {
        flip_negated_extremes(child);
    }
    let Some(function) = negated_extreme(expr) else {
        return;
    };
    let taken = mem::replace(expr, Expr::NumberLiteral(NumberLiteral { val: 0. }));
    let mut flipped = flip(taken, function);
    flip_negated_extremes(&mut flipped);
    *expr = Expr::Unary(UnaryExpr {
        expr: Box::new(flipped),
    });
}

/// The opposite function, if the expression is the maximum or minimum of a negated subquery.
fn negated_extreme(expr: &Expr) -> Option<&'static str> {
    let Expr::Call(call) = expr else { return None };
    let opposite = match call.func.name {
        "max_over_time" => "min_over_time",
        "min_over_time" => "max_over_time",
        _ => return None,
    };
    let negated = matches!(
        &call.args.args[..],
        [arg] if matches!(&**arg, Expr::Subquery(subquery) if matches!(bare(&subquery.expr), Expr::Unary(_)))
    );
    negated.then_some(opposite)
}

fn flip(expr: Expr, function: &'static str) -> Expr {
    let Expr::Call(Call { mut func, mut args }) = expr else {
        return expr;
    };
    func.name = function;
    for arg in &mut args.args {
        if let Expr::Subquery(subquery) = &mut **arg
            && let Expr::Unary(negated) = bare(&subquery.expr)
        {
            subquery.expr = negated.expr.clone();
        }
    }
    Expr::Call(Call { func, args })
}
