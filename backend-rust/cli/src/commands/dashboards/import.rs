//! Checks dashboards before they are imported, so that a mistake is named without a server.
use crate::{
    commands::metrics::AGGREGATIONS,
    error::{Result, usage},
};
use serde::Deserialize;
use serde_json::Value;
use std::collections::HashMap;

const MAX_BYTES: usize = 5 << 20;
const MAX_CONFIG_BYTES: usize = 32 << 10;
const WIDGET_TYPES: [&str; 9] = [
    "line_chart",
    "area_chart",
    "stacked_area",
    "bar_chart",
    "single_value",
    "gauge",
    "table",
    "rating_bar",
    "breakdown_table",
];

/// Fields that are read by nothing here are listed for their types.
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Dashboard {
    schema_version: Option<i64>,
    name: Option<String>,
    #[serde(rename = "description")]
    _description: Option<String>,
    widgets: Option<Vec<Widget>>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Widget {
    #[serde(rename = "id")]
    _id: Option<String>,
    title: Option<String>,
    widget_type: Option<String>,
    #[serde(default)]
    config: Value,
}

#[derive(Default, Deserialize)]
struct Config {
    sources: Option<Vec<Source>>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Source {
    r#type: Option<String>,
    name: Option<String>,
    query: Option<String>,
    aggregation: Option<String>,
    #[serde(rename = "groupBy")]
    _group_by: Option<String>,
    #[serde(rename = "instant")]
    _instant: Option<bool>,
    #[serde(rename = "complement")]
    _complement: Option<bool>,
    #[serde(rename = "tagFilters")]
    _tag_filters: Option<HashMap<String, Option<String>>>,
}

type Checked = std::result::Result<(), String>;

fn is_blank(text: &Option<String>) -> bool {
    text.as_deref().unwrap_or_default().trim().is_empty()
}

pub fn parse(text: &str) -> Result {
    if text.len() > MAX_BYTES {
        return Err(usage("dashboard data exceeds 5 MiB"));
    }
    serde_json::from_str(text).map_err(|e| usage(format!("dashboard data is not JSON: {e}")))
}

/// Checks one dashboard, or a bundle of them.
pub fn check(data: &Value, mode: &str) -> Result<()> {
    if !matches!(mode, "create" | "upsert") {
        return Err(usage("mode must be create or upsert"));
    }
    if !data.is_object() {
        return Err(usage("dashboard data must be a JSON object"));
    }
    let dashboards = match data.get("dashboards") {
        None => std::slice::from_ref(data),
        Some(_) if data["schemaVersion"] != 1 => {
            return Err(usage("bundle schemaVersion must be 1"));
        }
        Some(Value::Array(dashboards)) if !dashboards.is_empty() => dashboards,
        Some(_) => return Err(usage("dashboards must be a nonempty array")),
    };
    for (n, dashboard) in (1..).zip(dashboards) {
        let checked = Dashboard::deserialize(dashboard)
            .map_err(|e| e.to_string())
            .and_then(|dashboard| dashboard.check());
        checked.map_err(|e| usage(format!("dashboard {n}: {e}")))?;
    }
    Ok(())
}

impl Dashboard {
    fn check(&self) -> Checked {
        if let Some(version) = self
            .schema_version
            .filter(|version| !(0..=1).contains(version))
        {
            return Err(format!("unsupported schemaVersion {version}"));
        }
        let name = self.name.as_deref().unwrap_or_default().trim();
        if !(1..=100).contains(&name.chars().count()) {
            return Err("name must contain 1 to 100 characters".into());
        }
        let widgets = self.widgets.as_ref().filter(|widgets| widgets.len() <= 100);
        let widgets = widgets.ok_or(
            "widgets must be an array of at most 100 widgets (use [] for an empty dashboard)",
        )?;
        for (n, widget) in (1..).zip(widgets) {
            widget.check().map_err(|e| format!("widget {n}{e}"))?;
        }
        Ok(())
    }
}

impl Widget {
    fn check(&self) -> Checked {
        if is_blank(&self.title) {
            return Err(" needs a title".into());
        }
        let kind = self.widget_type.as_deref().unwrap_or_default();
        if !WIDGET_TYPES.contains(&kind) {
            return Err(format!(" has unsupported widgetType {kind:?}"));
        }
        if self.config.to_string().len() > MAX_CONFIG_BYTES {
            return Err(" config exceeds 32 KiB".into());
        }
        let config = Option::<Config>::deserialize(&self.config);
        let config = config.map_err(|e| format!(" config: {e}"))?;
        let sources = config.unwrap_or_default().sources.unwrap_or_default();
        if sources.is_empty() {
            return Err(" needs config.sources with at least one metric".into());
        }
        for (n, source) in (1..).zip(&sources) {
            source.check(kind).map_err(|e| format!(" source {n}{e}"))?;
        }
        Ok(())
    }
}

impl Source {
    fn check(&self, widget: &str) -> Checked {
        match self.r#type.as_deref() {
            Some("promql" | "logql" | "traceql")
                if matches!(widget, "rating_bar" | "breakdown_table") =>
            {
                Err(format!(": {widget} widgets take metric sources only"))
            }
            Some(language @ ("promql" | "logql" | "traceql")) if is_blank(&self.query) => {
                Err(format!(": a {language} source needs a query"))
            }
            Some("promql" | "logql" | "traceql") => Ok(()),
            Some("metric") if !is_blank(&self.name) => {
                let aggregation = self.aggregation.as_deref().unwrap_or_default();
                if aggregation.is_empty() || AGGREGATIONS.contains(&aggregation) {
                    return Ok(());
                }
                Err(format!(
                    ": unsupported aggregation {aggregation:?}; use one of {}",
                    AGGREGATIONS.join(", ")
                ))
            }
            _ => Err(
                " needs type metric and a name, or type promql, logql or traceql and a query"
                    .into(),
            ),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn problem(data: Value) -> String {
        check(&data, "create").unwrap_err().message
    }

    #[test]
    fn names_the_mistake() {
        let widget = |config: Value| {
            json!({"name": "a", "widgets": [
                {"title": "t", "widgetType": "rating_bar", "config": config},
            ]})
        };
        assert!(check(&json!({"name": "a", "widgets": [], "later": 1}), "upsert").is_ok());
        let source =
            json!({"sources": [{"type": "metric", "name": "m", "tagFilters": {"a": "b"}}]});
        assert!(check(&widget(source), "create").is_ok());
        assert_eq!(
            problem(widget(json!(null))),
            "dashboard 1: widget 1 needs config.sources with at least one metric"
        );
        assert_eq!(
            problem(widget(
                json!({"sources": [{"type": "promql", "query": "up"}]})
            )),
            "dashboard 1: widget 1 source 1: rating_bar widgets take metric sources only"
        );
        assert_eq!(
            problem(json!({"name": 5})),
            "dashboard 1: invalid type: integer `5`, expected a string"
        );
        assert_eq!(problem(json!([])), "dashboard data must be a JSON object");
        assert_eq!(
            problem(json!({"schemaVersion": 1, "dashboards": []})),
            "dashboards must be a nonempty array"
        );
    }
}
