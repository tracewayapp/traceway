//! The stacks of a profile, added up: as a flame graph or by function.

use std::{
    cmp::Reverse,
    collections::{BTreeMap, BTreeSet},
};

use serde::Serialize;

use crate::models::profile::Stacks;

/// How much of a flame graph is drawn.
const MAX_DEPTH: usize = 256;
const MAX_NODES: usize = 60_000;

#[derive(Default)]
struct Node {
    value: i64,
    own: i64,
    children: BTreeMap<String, Node>,
}

/// A function in a flame graph, with those it called, the most expensive first.
#[derive(Serialize)]
pub struct Flame {
    name: String,
    value: i64,
    #[serde(rename = "self")]
    own: i64,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    children: Vec<Flame>,
}

impl Node {
    fn of(stacks: &Stacks) -> Self {
        let mut root = Self::default();
        let mut nodes = 0;
        for (frames, &value) in stacks {
            let mut node = &mut root;
            node.value = node.value.wrapping_add(value);
            let depth = frames.len().min(MAX_DEPTH);
            for (at, frame) in frames[..depth].iter().enumerate() {
                if nodes >= MAX_NODES && !node.children.contains_key(frame) {
                    break;
                }
                node = node.children.entry(frame.clone()).or_insert_with(|| {
                    nodes += 1;
                    Self::default()
                });
                node.value = node.value.wrapping_add(value);
                if at + 1 == depth {
                    node.own = node.own.wrapping_add(value);
                }
            }
        }
        root
    }

    fn named(self, name: String) -> Flame {
        let children = self.children.into_iter();
        let mut children: Vec<_> = children.map(|(name, node)| node.named(name)).collect();
        children.sort_by_key(|child| Reverse(child.value));
        Flame {
            name,
            value: self.value,
            own: self.own,
            children,
        }
    }
}

/// What a function took by itself, and with what it called.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Function {
    name: String,
    flat: i64,
    cum: i64,
    flat_pct: f64,
    cum_pct: f64,
}

/// The flame graph of `stacks`.
pub fn flame(stacks: &Stacks) -> Flame {
    Node::of(stacks).named("root".to_owned())
}

/// Every function in `stacks`, the most expensive first.
pub fn functions(stacks: &Stacks) -> Vec<Function> {
    let mut functions = BTreeMap::<_, (i64, i64)>::new();
    let mut total = 0i64;
    for (frames, &value) in stacks {
        total = total.wrapping_add(value);
        for name in frames.iter().collect::<BTreeSet<_>>() {
            let (flat, cum) = functions.entry(name).or_default();
            if Some(name) == frames.last() {
                *flat = flat.wrapping_add(value);
            }
            *cum = cum.wrapping_add(value);
        }
    }
    let mut functions: Vec<_> = functions.into_iter().collect();
    functions.sort_by_key(|&(_, cost)| Reverse(cost));
    let percent = |value: i64| {
        if total > 0 {
            value as f64 / total as f64 * 100.
        } else {
            0.
        }
    };
    functions
        .into_iter()
        .map(|(name, (flat, cum))| Function {
            name: name.clone(),
            flat,
            cum,
            flat_pct: percent(flat),
            cum_pct: percent(cum),
        })
        .collect()
}
