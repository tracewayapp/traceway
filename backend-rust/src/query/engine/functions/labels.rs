//! `label_replace` and `label_join`.

use std::collections::BTreeSet;

use promql_parser::parser::Expr;
use regex::Regex;

use super::string;
use crate::{
    error::{Result, validation},
    query::{
        Labels,
        engine::{
            eval::{Found, repeated_labels},
            histogram::Values,
        },
        is_label_name, re2,
    },
};

pub fn check_label(name: &str) -> Result<()> {
    if is_label_name(name) {
        Ok(())
    } else {
        Err(validation("invalid label name"))
    }
}

enum Change<'a> {
    Replace {
        source: &'a str,
        pattern: Regex,
        replacement: &'a str,
    },
    Join {
        sources: Vec<&'a str>,
        separator: &'a str,
    },
}

const MAX_LABEL_BYTES: usize = 16 << 10;

impl Change<'_> {
    /// The new value, or none when the label stays as it is.
    fn value(&self, labels: &Labels) -> Result<Option<String>> {
        let get = |name: &str| labels.get(name).map_or("", String::as_str);
        match self {
            Self::Replace {
                source,
                pattern,
                replacement,
            } => {
                let Some(captures) = pattern.captures(get(source)) else {
                    return Ok(None);
                };
                let mut value = String::new();
                expand_bounded(&captures, replacement, &mut value, MAX_LABEL_BYTES)?;
                Ok(Some(value))
            }
            Self::Join { sources, separator } => {
                let mut value = String::new();
                for (i, source) in sources.iter().enumerate() {
                    if i > 0 {
                        push_bounded(&mut value, separator, MAX_LABEL_BYTES)?;
                    }
                    push_bounded(&mut value, get(source), MAX_LABEL_BYTES)?;
                }
                Ok(Some(value))
            }
        }
    }
}

fn push_bounded(out: &mut String, part: &str, limit: usize) -> Result<()> {
    if out.len().saturating_add(part.len()) > limit {
        return Err(validation(&format!("label value exceeds {limit} bytes")));
    }
    out.push_str(part);
    Ok(())
}

/// Expands `$name` / `${name}` / `$0` / `$$` captures while enforcing a hard output byte limit.
fn expand_bounded(
    captures: &regex::Captures<'_>,
    replacement: &str,
    out: &mut String,
    limit: usize,
) -> Result<()> {
    let bytes = replacement.as_bytes();
    let mut i = 0;
    while i < bytes.len() {
        let Some(rel) = bytes[i..].iter().position(|&b| b == b'$') else {
            push_bounded(out, &replacement[i..], limit)?;
            break;
        };
        if rel > 0 {
            push_bounded(out, &replacement[i..i + rel], limit)?;
        }
        i += rel + 1;
        if i >= bytes.len() {
            push_bounded(out, "$", limit)?;
            break;
        }
        if bytes[i] == b'$' {
            push_bounded(out, "$", limit)?;
            i += 1;
            continue;
        }
        if bytes[i] == b'{' {
            if let Some(close) = bytes[i + 1..].iter().position(|&b| b == b'}') {
                let name = &replacement[i + 1..i + 1 + close];
                i += close + 2;
                if let Some(matched) = capture_by_ref(captures, name) {
                    push_bounded(out, matched, limit)?;
                }
                continue;
            }
            push_bounded(out, "${", limit)?;
            i += 1;
            continue;
        }
        let start = i;
        while i < bytes.len() && (bytes[i].is_ascii_alphanumeric() || bytes[i] == b'_') {
            i += 1;
        }
        if i == start {
            push_bounded(out, "$", limit)?;
            continue;
        }
        if let Some(matched) = capture_by_ref(captures, &replacement[start..i]) {
            push_bounded(out, matched, limit)?;
        }
    }
    Ok(())
}

fn capture_by_ref<'t>(captures: &regex::Captures<'t>, name: &str) -> Option<&'t str> {
    if let Ok(index) = name.parse::<usize>() {
        captures.get(index).map(|m| m.as_str())
    } else {
        captures.name(name).map(|m| m.as_str())
    }
}

/// The arguments are the vector, the label to set and then what each function sets it to.
pub fn change(function: &str, args: &[&Expr], found: Found) -> Result<Found> {
    let texts: Vec<&str> = args[1..]
        .iter()
        .map(|arg| string(arg))
        .collect::<Result<_>>()?;
    let changed = texts[0];
    check_label(changed)?;
    let change = if function == "label_replace" {
        let pattern = texts[3];
        Change::Replace {
            replacement: texts[1],
            source: texts[2],
            pattern: re2::matcher(pattern).map_err(|_| {
                validation(&format!(
                    "invalid regular expression in label_replace(): {pattern}"
                ))
            })?,
        }
    } else {
        Change::Join {
            separator: texts[1],
            sources: texts[2..].to_vec(),
        }
    };
    let mut seen = BTreeSet::new();
    let mut relabel = |mut labels: Labels| {
        match change.value(&labels)? {
            None => None,
            Some(value) if value.is_empty() => labels.remove(changed),
            Some(value) => labels.insert(changed.to_owned(), value),
        };
        if seen.insert(labels.clone()) {
            Ok(labels)
        } else {
            Err(repeated_labels())
        }
    };
    let mut result = Found::default();
    for (labels, number) in found.numbers {
        result.numbers.push((relabel(labels)?, number));
    }
    result.histograms = found
        .histograms
        .into_iter()
        .map(|(labels, histogram)| Ok((relabel(labels)?, histogram)))
        .collect::<Result<Values>>()?;
    Ok(result)
}
