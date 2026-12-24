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

impl Change<'_> {
    /// The new value, or none when the label stays as it is.
    fn value(&self, labels: &Labels) -> Option<String> {
        let get = |name: &str| labels.get(name).map_or("", String::as_str);
        match self {
            Self::Replace {
                source,
                pattern,
                replacement,
            } => {
                let mut value = String::new();
                pattern
                    .captures(get(source))?
                    .expand(replacement, &mut value);
                Some(value)
            }
            Self::Join { sources, separator } => {
                let values: Vec<_> = sources.iter().map(|source| get(source)).collect();
                Some(values.join(separator))
            }
        }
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
        match change.value(&labels) {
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
