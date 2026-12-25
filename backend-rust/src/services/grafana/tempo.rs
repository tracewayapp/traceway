//! TraceQL metrics queries of Tempo panels. A widget cannot draw what a search finds.

use serde_json::{Value, json};

use super::{
    MAX_QUERY,
    panel::set_label,
    text,
    variables::{Variables, literal, unquoted, uses_variable},
};
use crate::query::traceql_metrics;

const NOT_TEXT: &str = "only TraceQL queries written as text can be converted";
const NOT_SELECTED: &str = "it uses an embedded variable or a variable without a saved selection. Traceway has no dashboard variables";

/// The source for a query and the variables that were fixed in it, or why there is none.
pub fn source(variables: &Variables, target: &Value) -> Result<(Value, Vec<String>), String> {
    let query = match &target["query"] {
        Value::String(query) => query.trim(),
        Value::Null => "",
        _ => return Err(NOT_TEXT.into()),
    };
    if !matches!(target["queryType"].as_str(), Some("" | "traceql"))
        && !target["queryType"].is_null()
    {
        return Err(NOT_TEXT.into());
    }
    let instant = match &target["metricsQueryType"] {
        Value::Null => false,
        mode if mode == "" || mode == "range" => false,
        mode if mode == "instant" => true,
        _ => return Err("expected range or instant mode".into()),
    };
    if query.is_empty() {
        return Err("no TraceQL text".into());
    }
    let (query, pinned) = pin(variables, query)?;
    if uses_variable(&query) {
        return Err("unresolved dashboard variable".into());
    }
    if !traceql_metrics(&query)? {
        return Err("it searches traces, and a widget charts TraceQL metrics queries only".into());
    }
    let mut source = json!({"type": "traceql", "query": query});
    if instant {
        source["instant"] = json!(true);
    }
    set_label(&mut source, text(target, "legendFormat"));
    Ok((source, pinned))
}

/// Puts the saved selection in the place of every string that is a variable.
fn pin(variables: &Variables, query: &str) -> Result<(String, Vec<String>), String> {
    let too_long = || format!("the query exceeds {MAX_QUERY} bytes");
    if query.len() > MAX_QUERY {
        return Err(too_long());
    }
    let mut out = String::new();
    let mut pinned = vec![];
    let mut rest = query;
    while let Some(at) = rest.find(['"', '`']) {
        let operand = literal(&rest[at..]);
        let Some(reference) = unquoted(operand) else {
            return Err("unterminated string".into());
        };
        out += &rest[..at];
        if uses_variable(operand) {
            let selected = variables.selected(out.trim_end(), reference);
            out += selected.ok_or(NOT_SELECTED)?;
            pinned.push(reference.to_owned());
        } else {
            out += operand;
        }
        if out.len() > MAX_QUERY {
            return Err(too_long());
        }
        rest = &rest[at + operand.len()..];
    }
    out += rest;
    if out.len() > MAX_QUERY {
        return Err(too_long());
    }
    Ok((out, pinned))
}
