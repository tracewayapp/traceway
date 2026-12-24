//! What the PromQL around range aggregations does with their labels, so that they make no more
//! series than it needs.

use std::collections::{BTreeSet, HashMap};

use promql_parser::parser::{Expr, LabelModifier, token::T_SUM};

use super::ast::placeholder_index;
use crate::query::tree::walk;

#[derive(Default)]
pub struct Hints {
    /// The labels the query names anywhere.
    pub named: BTreeSet<String>,
    /// The labels a sum directly around a range aggregation keeps, by the index of the aggregation.
    pub sums: HashMap<usize, Vec<String>>,
}

impl Hints {
    pub fn of(expr: &Expr) -> Self {
        let mut hints = Self::default();
        walk(expr, &mut |expr| hints.add(expr));
        hints
    }

    fn add(&mut self, expr: &Expr) {
        match expr {
            Expr::Aggregate(aggregate) => {
                let labels = aggregate.modifier.as_ref().map(LabelModifier::labels);
                self.name(labels.into_iter().flat_map(|l| &l.labels));
                let kept = match &aggregate.modifier {
                    None => Some(vec![]),
                    Some(LabelModifier::Include(labels)) => Some(labels.labels.clone()),
                    Some(LabelModifier::Exclude(_)) => None,
                };
                if aggregate.op.id() == T_SUM
                    && let (Some(kept), Some(range)) = (kept, range_of(&aggregate.expr))
                {
                    self.sums.insert(range, kept);
                }
            }
            Expr::Binary(binary) => {
                if let Some(modifier) = &binary.modifier {
                    let matching = modifier.matching.as_ref().map(LabelModifier::labels);
                    self.name(matching.into_iter().flat_map(|l| &l.labels));
                    self.name(modifier.card.labels().into_iter().flat_map(|l| &l.labels));
                }
            }
            Expr::Call(call) => {
                let sources = match call.func.name {
                    "label_replace" => 3..4,
                    "label_join" => 3..usize::MAX,
                    _ => 0..0,
                };
                for (i, arg) in call.args.args.iter().enumerate() {
                    if let Expr::StringLiteral(name) = &**arg
                        && sources.contains(&i)
                    {
                        self.named.insert(name.val.clone());
                    }
                }
            }
            _ => {}
        }
    }

    fn name<'a>(&mut self, labels: impl Iterator<Item = &'a String>) {
        self.named.extend(labels.cloned());
    }
}

fn range_of(expr: &Expr) -> Option<usize> {
    match expr {
        Expr::Paren(paren) => range_of(&paren.expr),
        Expr::VectorSelector(selector) => placeholder_index(selector.name.as_deref()?),
        _ => None,
    }
}
