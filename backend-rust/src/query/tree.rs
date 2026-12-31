//! Walks a PromQL expression.

use promql_parser::parser::Expr;

/// The expressions directly inside another.
pub fn children(expr: &Expr) -> Vec<&Expr> {
    match expr {
        Expr::Aggregate(aggregate) => {
            let param = aggregate.param.as_deref();
            [Some(&*aggregate.expr), param]
                .into_iter()
                .flatten()
                .collect()
        }
        Expr::Binary(binary) => vec![&binary.lhs, &binary.rhs],
        Expr::Call(call) => call.args.args.iter().map(|arg| &**arg).collect(),
        Expr::Paren(paren) => vec![&paren.expr],
        Expr::Unary(unary) => vec![&unary.expr],
        Expr::Subquery(subquery) => vec![&subquery.expr],
        Expr::VectorSelector(_)
        | Expr::MatrixSelector(_)
        | Expr::Extension(_)
        | Expr::NumberLiteral(_)
        | Expr::StringLiteral(_) => vec![],
    }
}

/// Shows `visit` the expression and every one inside it.
pub fn walk<'a>(expr: &'a Expr, visit: &mut impl FnMut(&'a Expr)) {
    visit(expr);
    for child in children(expr) {
        walk(child, visit);
    }
}

pub fn children_mut(expr: &mut Expr) -> Vec<&mut Expr> {
    match expr {
        Expr::Aggregate(aggregate) => {
            let param = aggregate.param.as_deref_mut();
            [Some(&mut *aggregate.expr), param]
                .into_iter()
                .flatten()
                .collect()
        }
        Expr::Binary(binary) => vec![&mut binary.lhs, &mut binary.rhs],
        Expr::Call(call) => call.args.args.iter_mut().map(|arg| &mut **arg).collect(),
        Expr::Paren(paren) => vec![&mut paren.expr],
        Expr::Unary(unary) => vec![&mut unary.expr],
        Expr::Subquery(subquery) => vec![&mut subquery.expr],
        Expr::VectorSelector(_)
        | Expr::MatrixSelector(_)
        | Expr::Extension(_)
        | Expr::NumberLiteral(_)
        | Expr::StringLiteral(_) => vec![],
    }
}
