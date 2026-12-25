//! Importing dashboards that Grafana exported, as far as Traceway has something like their panels.

mod fallback;
mod panel;
mod tempo;
mod variables;

use axum::http::StatusCode;
use serde_json::{Value, json};

use crate::{
    error::{Error, Result, validation},
    models::dashboard::Definition,
};
use panel::Converter;

const MAX_QUERY: usize = 16384;

pub fn text<'a>(value: &'a Value, key: &str) -> &'a str {
    value[key].as_str().unwrap_or_default()
}

/// The dashboard in a file: Grafana's API and its newer versions put it into another object.
pub fn dashboard(file: &Value) -> Result<&Value> {
    let is_resource = file["kind"] == "Dashboard" && file["spec"].is_object();
    let dashboard = match &file["dashboard"] {
        Value::Null if is_resource => &file["spec"],
        Value::Null => file,
        wrapped => wrapped,
    };
    let panels = &dashboard["panels"];
    if !dashboard.is_object() || !(panels.is_null() || panels.is_array()) {
        return Err(validation(
            "The file is not a valid Grafana dashboard export.",
        ));
    }
    Ok(dashboard)
}

pub fn convert(exported: &Value) -> Result<(Definition, Vec<String>)> {
    let mut converter = Converter::new(exported);
    let panels = flatten(&exported["panels"]);
    if panels.is_empty() {
        converter
            .warnings
            .push("No panels found. Export the dashboard in Grafana’s Classic JSON format.".into());
    }
    let mut widgets = vec![];
    for panel in panels {
        widgets.extend(converter.panel(panel)?);
    }
    let warnings = converter.warnings;
    let refused = |message: &str| {
        let body = json!({"error": message, "warnings": warnings});
        Error::json(StatusCode::UNPROCESSABLE_ENTITY, body)
    };
    if widgets.is_empty() {
        return Err(refused(
            "No panels could be converted from this Grafana dashboard.",
        ));
    }
    let mut definition = Definition::new(widgets);
    definition.check().map_err(|error| match error.status() {
        422 => refused(error.message()),
        _ => error,
    })?;
    Ok((definition, warnings))
}

/// The panels of a dashboard, those of its collapsed rows included.
fn flatten(panels: &Value) -> Vec<&Value> {
    let panels = panels.as_array().into_iter().flatten();
    panels
        .flat_map(|panel| match text(panel, "type") {
            "row" => flatten(&panel["panels"]),
            _ => vec![panel],
        })
        .collect()
}
