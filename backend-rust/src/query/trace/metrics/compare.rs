//! `compare`: how often each value of each attribute is on the spans of a selection, and how often
//! on the others.

use std::collections::{HashMap, HashSet};

use indexmap::IndexMap;
use opentelemetry_proto::tonic::common::v1::AnyValue;

use super::{
    series::{Label, series_key},
    store::Store,
};
use crate::{
    error::Result,
    query::trace::{
        Deadline,
        ast::{Intrinsic, Selection},
        eval::{Selected, View},
        tree::{DEBUG_IDS, Trace},
        value::Value,
    },
};

const MAX_ATTRIBUTES: usize = 100;
/// How many values of an attribute are counted on each side.
pub const MAX_VALUES: usize = 100;
const SIDE: &str = "__meta_type";

/// The intrinsics that spans share. The others are of one span or of a whole trace, or measure
/// something.
const INTRINSICS: [(&str, Intrinsic); 6] = [
    ("span:name", Intrinsic::Name),
    ("span:status", Intrinsic::Status),
    ("span:statusMessage", Intrinsic::StatusMessage),
    ("span:kind", Intrinsic::Kind),
    ("instrumentation:name", Intrinsic::ScopeName),
    ("instrumentation:version", Intrinsic::ScopeVersion),
];

#[derive(Debug, Default)]
pub struct Sides {
    attributes: HashSet<String>,
    /// How many spans have each value, by the key of its series, for each side and attribute.
    counts: HashMap<(&'static str, String), HashMap<String, i64>>,
}

impl Selection {
    fn includes(&self, deadline: Deadline, trace: &Trace, selected: Selected) -> Result<bool> {
        let start = trace.spans[selected.span].start();
        let in_window = self
            .window
            .is_none_or(|(after, until)| start > after && start <= until);
        Ok(in_window && self.filter.select(deadline, trace, selected)?.is_some())
    }
}

fn labels(side: &str, attribute: &str, value: Value) -> Vec<Label> {
    let label = |key: &str, value| Label {
        key: key.to_owned(),
        value,
    };
    vec![label(SIDE, side.into()), label(attribute, value)]
}

impl Sides {
    /// Whether the attribute is one of those counted, of which there are only so many.
    fn admits(&mut self, attribute: &str) -> bool {
        if self.attributes.contains(attribute) {
            return true;
        }
        let room = self.attributes.len() < MAX_ATTRIBUTES;
        if room {
            self.attributes.insert(attribute.to_owned());
        }
        room
    }

    pub fn observe(
        &mut self,
        deadline: Deadline,
        selection: &Selection,
        store: &mut Store,
        trace: &Trace,
        selected: Selected,
        step: usize,
    ) -> Result<()> {
        let side = if selection.includes(deadline, trace, selected)? {
            "selection"
        } else {
            "baseline"
        };
        let view = View::new(trace, selected);
        for (attribute, intrinsic) in INTRINSICS {
            let value = view.intrinsic(intrinsic);
            if value != Value::from("") {
                self.count(store, side, attribute, value, step)?;
            }
        }
        for (attribute, value) in self.attributes_of(&view) {
            self.count(store, side, &attribute, value, step)?;
        }
        Ok(())
    }

    /// The attributes of a span that are counted, each with the value a filter would read.
    fn attributes_of(&mut self, view: &View<'_>) -> Vec<(String, Value)> {
        let span = view.span;
        let scope = span.scope.as_ref().map(|scope| &scope.attributes[..]);
        let mut sent: IndexMap<String, Option<&AnyValue>> = IndexMap::new();
        for (prefix, attributes) in [
            ("span", &span.otlp.attributes[..]),
            ("resource", &span.resource),
            ("instrumentation", scope.unwrap_or_default()),
        ] {
            for kv in attributes.iter().filter(|kv| kv.key != DEBUG_IDS) {
                let attribute = format!("{prefix}.{}", kv.key);
                let value = kv.value.as_ref().filter(|value| value.value.is_some());
                let known = value.is_some() || self.attributes.contains(&attribute);
                if known && self.admits(&attribute) {
                    sent.insert(attribute, value);
                }
            }
        }
        let read = |(attribute, value): (String, Option<&AnyValue>)| {
            let value = match attribute.as_str() {
                "resource.service.name" => span.resource_attribute("service.name"),
                _ => Some(value.into()),
            };
            (attribute, value.unwrap_or_default())
        };
        sent.into_iter().map(read).collect()
    }

    fn count(
        &mut self,
        store: &mut Store,
        side: &'static str,
        attribute: &str,
        value: Value,
        step: usize,
    ) -> Result<()> {
        if value.is_nil() || !self.admits(attribute) {
            return Ok(());
        }
        let total = labels(&format!("{side}_total"), attribute, Value::Nil);
        store.cell(total, step)?.count += 1;
        if matches!(value, Value::Array(_)) {
            return Ok(());
        }
        let labels = labels(side, attribute, value);
        let counts = self.counts.entry((side, attribute.to_owned())).or_default();
        let key = series_key(&labels);
        if counts.len() == MAX_VALUES && !counts.contains_key(&key) {
            return Ok(());
        }
        store.cell(labels, step)?.count += 1;
        *counts.entry(key).or_default() += 1;
        Ok(())
    }

    /// Drops, on each side, all but the most frequent values of each attribute.
    pub fn keep_top(&self, top: usize, store: &mut Store) {
        for counts in self.counts.values() {
            let mut ranked: Vec<(&String, &i64)> = counts.iter().collect();
            ranked.sort_by(|a, b| b.1.cmp(a.1).then(a.0.cmp(b.0)));
            for (series, _) in ranked.into_iter().skip(top) {
                store.groups.remove(series);
            }
        }
    }
}
