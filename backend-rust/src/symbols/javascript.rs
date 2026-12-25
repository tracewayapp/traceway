//! JavaScript stacks read through the source maps of their project.

use std::{
    collections::{BTreeMap, HashMap},
    sync::{Arc, LazyLock},
};

use opentelemetry_proto::tonic::common::v1::KeyValue;
use regex::Regex;
use uuid::Uuid;

use super::{
    base,
    cache::{self, Artifact, Fail},
    canonicalize, index, mapfile,
};
use crate::ingest;

const MAX_FRAMES: usize = 50;
const MAX_IDS: usize = 500;
const MAX_IDS_TEXT: usize = 64 << 10;

/// The debug id of each bundle a stack runs through, by the bundle's name.
type Ids = BTreeMap<String, String>;

/// A debug id in the spelling its files are stored under.
pub fn debug_id(text: &str) -> Option<String> {
    let text = text.trim();
    let id = Uuid::parse_str(text).ok()?.to_string();
    id.eq_ignore_ascii_case(text).then_some(id)
}

/// The debug ids of a stack's bundles, from the first of these sets to carry any.
pub fn ids(sets: &[&[KeyValue]]) -> Option<Ids> {
    let text = sets
        .iter()
        .map(|attributes| ingest::string_attr(attributes, "traceway.debug_ids"))
        .find(|text| !text.is_empty())
        .filter(|text| text.len() <= MAX_IDS_TEXT)?;
    serde_json::from_str(text)
        .ok()
        .filter(|ids: &Ids| ids.len() <= MAX_IDS)
}

/// Whether the stacks of this SDK are JavaScript.
pub fn js(language: &str, scope: &str) -> bool {
    let language = language.to_lowercase();
    matches!(
        language.as_str(),
        "webjs" | "nodejs" | "javascript" | "typescript"
    ) || scope == "next.js"
        || scope.starts_with('@') && scope.contains('/')
}

/// A canonical JavaScript stack with the location, and the function before it, of each frame a
/// map of the project covers.
pub fn resolve(project: &str, stack: &str, ids: Option<&Ids>) -> String {
    let mut maps = Maps {
        directory: format!("sourcemaps/{project}"),
        ids,
        found: HashMap::new(),
    };
    let mut output: Vec<String> = vec![];
    let mut resolved = 0;
    for line in stack.split('\n') {
        let frame = Frame::parse(line).filter(|_| resolved < MAX_FRAMES);
        let place = frame.and_then(|frame| Some((frame.indent, maps.place(&frame)?)));
        let Some((indent, place)) = place else {
            output.push(line.to_owned());
            continue;
        };
        resolved += 1;
        if !place.function.is_empty()
            && let Some(caller) = output.last_mut()
            && caller.trim().ends_with("()")
        {
            let start = caller.len() - caller.trim_start().len();
            *caller = format!("{}{}()", &caller[..start], place.function);
        }
        let file = match place.file.as_str() {
            "" => "<unknown>",
            file => file,
        };
        output.push(format!("{indent}{file}:{}:{}", place.line, place.col));
    }
    output.join("\n")
}

/// The stack inside a replay's error log line, or the line as it is when no frame of it resolves.
pub fn recording(project: &str, text: &str, ids: Option<&Ids>) -> String {
    let canonical = canonicalize(text);
    let resolved = resolve(project, &canonical, ids);
    if canonical == text || resolved == canonical {
        return text.to_owned();
    }
    resolved
}

struct Frame<'a> {
    indent: &'a str,
    path: &'a str,
    /// Counted from 0, as a source map counts them.
    line: u32,
    col: u32,
}

impl<'a> Frame<'a> {
    fn parse(line: &'a str) -> Option<Self> {
        static FRAME: LazyLock<Regex> =
            LazyLock::new(|| Regex::new(r"^([\t\n\f\r ]{4})(.+):([0-9]+):([0-9]+)$").unwrap());
        let (_, [indent, path, line, col]) = FRAME.captures(line)?.extract();
        Some(Frame {
            indent,
            path,
            line: line.parse::<u32>().ok()?.checked_sub(1)?,
            // Some engines count columns from 0.
            col: col.parse::<u32>().ok()?.saturating_sub(1),
        })
    }
}

/// The source maps one stack asked for, found or not.
struct Maps<'a> {
    directory: String,
    ids: Option<&'a Ids>,
    found: HashMap<String, Option<Arc<Artifact>>>,
}

impl Maps<'_> {
    fn place(&mut self, frame: &Frame) -> Option<mapfile::Frame> {
        let name = base(frame.path.split(['?', '#']).next()?);
        let id = self.ids.and_then(|ids| {
            [frame.path, name]
                .into_iter()
                .find_map(|bundle| debug_id(ids.get(bundle)?))
        });
        let map = id
            .and_then(|id| self.find(format!("{}/by-debug-id/{id}.js", self.directory)))
            .or_else(|| self.find(format!("{}/{name}", self.directory)))?;
        mapfile::lookup(map.index(), frame.line, frame.col)
    }

    fn find(&mut self, bundle: String) -> Option<Arc<Artifact>> {
        let entry = self.found.entry(bundle);
        entry.or_insert_with_key(|bundle| compiled(bundle)).clone()
    }
}

/// The index of a bundle's map. A map without its bundle still tells where a frame is.
fn compiled(bundle: &str) -> Option<Arc<Artifact>> {
    let map = format!("{bundle}.map");
    cache::index(&index(&map), mapfile::valid, || {
        let map = cache::read(&map)?;
        let bundle = match cache::read(bundle) {
            Err(Fail::Missing) => vec![],
            bundle => bundle?,
        };
        mapfile::build(&map, &bundle).map_err(Fail::Broken)
    })
}
