//! Relates spans through the tree of their trace.

use std::collections::HashMap;

use super::{
    ast::{Keep, Relation},
    pipeline::{Set, union},
    tree::Trace,
};

/// The spans of `to`, and of `from` when both are kept, that the relation holds or fails for.
pub fn relate(trace: &Trace, relation: Relation, keep: Keep, from: Set, to: Set) -> Set {
    let select = |mut set: Set, related: Vec<bool>, wanted: bool| {
        set.retain(|selected| related[selected.span] == wanted);
        set
    };
    let forwards = related(trace, relation, &from);
    let to = select(to, forwards, keep != Keep::Unrelated);
    if keep != Keep::Both {
        return to;
    }
    let backwards = related(trace, relation.reversed(), &to);
    let from = select(from, backwards, true);
    union(vec![to, from])
}

/// For each span of the trace, whether it stands in the relation to one of `from`.
fn related(trace: &Trace, relation: Relation, from: &Set) -> Vec<bool> {
    let spans = &trace.spans;
    let mut given = vec![false; spans.len()];
    for selected in from {
        given[selected.span] = true;
    }
    let mut related = vec![false; spans.len()];
    match relation {
        Relation::Child | Relation::Descendant => {
            for &span in &trace.downwards {
                if let Some(parent) = spans[span].parent {
                    let further = relation == Relation::Descendant && related[parent];
                    related[span] = given[parent] || further;
                }
            }
        }
        Relation::Parent | Relation::Ancestor => {
            for &span in trace.downwards.iter().rev() {
                if let Some(parent) = spans[span].parent {
                    let further = relation == Relation::Ancestor && related[span];
                    related[parent] |= given[span] || further;
                }
            }
        }
        // Siblings need not have their parent in the trace.
        Relation::Sibling => {
            let mut siblings: HashMap<&str, usize> = HashMap::new();
            for selected in from {
                *siblings.entry(&spans[selected.span].parent_id).or_default() += 1;
            }
            for (i, span) in spans
                .iter()
                .enumerate()
                .filter(|(_, s)| !s.parent_id.is_empty())
            {
                let count = siblings.get(span.parent_id.as_str()).copied();
                related[i] = count.unwrap_or_default() > usize::from(given[i]);
            }
        }
    }
    related
}
