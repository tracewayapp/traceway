//! The stacks of a profile, added up: as a flame graph, by function, or as a file for pprof.

use std::{
    cmp::Reverse,
    collections::{BTreeMap, BTreeSet, HashMap},
    sync::Arc,
};

use axum::{Json, extract::State, response::IntoResponse};
use serde::{Deserialize, Serialize};
use serde_json::Value;

use super::{
    pprof,
    read::{Samples, labels_in},
};
use crate::{
    account::Project,
    app::App,
    error::{Result, err, internal},
    http::extract::Body,
};

/// How much of a flame graph is drawn.
const MAX_DEPTH: usize = 256;
const MAX_NODES: usize = 60_000;

/// What each stack adds up to, by the names of its functions, the outermost first.
type Stacks = BTreeMap<Vec<String>, i64>;

fn stacks(app: &App, project: Project, samples: &Samples) -> Result<Stacks> {
    samples.check(app, &project.id)?;
    let join = if cfg!(feature = "pgch") {
        // A stack is stored again until its parts merge. ANY INNER would keep one sample of each stack too.
        "LEFT SEMI JOIN"
    } else {
        "JOIN"
    };
    let from = format!(
        "profiling_samples s {join} profiling_stacks st
        ON st.project_id=s.project_id AND st.service_name=s.service_name AND st.stack_hash=s.stack_hash"
    );
    let columns = "s.labels,s.value,s.server_name,s.profile_id,st.stack";
    // A gauge counts what is there now: the last profile of each server.
    let mut latest = HashMap::<String, String>::new();
    let mut stacks = Stacks::new();
    samples.read(&*app.view(None)?, project.id, columns, &from, |row| {
        if !samples.have(&labels_in(row, 0)?) {
            return Ok(());
        }
        if samples.is_gauge {
            let profile: String = row.get(3)?;
            let last = latest.entry(row.get(2)?);
            if *last.or_insert_with(|| profile.clone()) != profile {
                return Ok(());
            }
        }
        let frames = serde_json::from_value(row.get::<_, Value>(4)?).map_err(internal)?;
        let total = stacks.entry(frames).or_default();
        *total = total.wrapping_add(row.get(1)?);
        Ok(())
    })?;
    Ok(stacks)
}

#[derive(Default)]
struct Node {
    value: i64,
    own: i64,
    children: BTreeMap<String, Node>,
}

/// A function in a flame graph, with those it called, the most expensive first.
#[derive(Serialize)]
pub(super) struct Flame {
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

pub(super) fn flame(
    State(app): State<Arc<App>>,
    project: Project,
    Body(samples): Body<Samples>,
) -> Result<Json<Flame>> {
    let stacks = stacks(&app, project, &samples)?;
    Ok(Json(Node::of(&stacks).named("root".to_owned())))
}

#[derive(Deserialize)]
pub(super) struct Top {
    #[serde(flatten)]
    samples: Samples,
    #[serde(default)]
    limit: i64,
}

/// What a function took by itself, and with what it called.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Function {
    name: String,
    flat: i64,
    cum: i64,
    flat_pct: f64,
    cum_pct: f64,
}

pub(super) fn top(
    State(app): State<Arc<App>>,
    project: Project,
    Body(Top { samples, limit }): Body<Top>,
) -> Result<Json<Vec<Function>>> {
    let limit = if limit < 1 { 25 } else { limit.min(200) };
    let stacks = stacks(&app, project, &samples)?;
    let mut functions = functions(&stacks);
    functions.truncate(limit as usize);
    Ok(Json(functions))
}

/// Every function in `stacks`, the most expensive first.
fn functions(stacks: &Stacks) -> Vec<Function> {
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

#[derive(Deserialize)]
pub(super) struct Download {
    #[serde(flatten)]
    samples: Samples,
    #[serde(default)]
    unit: String,
}

pub(super) fn download(
    State(app): State<Arc<App>>,
    project: Project,
    Body(Download { samples, unit }): Body<Download>,
) -> Result<impl IntoResponse> {
    let stacks = stacks(&app, project, &samples)?;
    if stacks.is_empty() {
        return Err(err(404, "no profile data for the selected range"));
    }
    let file = pprof::write(&samples.of.kind, &unit, &stacks).map_err(internal)?;
    let name = format!("{}-{}", samples.of.service_name, samples.of.kind);
    let name = name.replace(|c: char| !c.is_ascii_alphanumeric() && c != '-', "_");
    let disposition = format!("attachment; filename=\"{name}.pprof\"");
    let headers = [
        ("content-disposition", disposition),
        ("content-type", "application/octet-stream".to_owned()),
    ];
    Ok((headers, file))
}
