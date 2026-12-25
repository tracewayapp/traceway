//! What a dashboard shows: its widgets, as they are stored and exchanged.

use std::collections::HashSet;

use serde::{Deserialize, Serialize};
use serde_json::Value;
use uuid::Uuid;

use crate::{
    error::{Result, internal, validation},
    json::or_default,
    query,
};

const MAX_WIDGETS: usize = 100;
const MAX_CONFIG: usize = 32768;
const TYPES: [&str; 9] = [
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

#[derive(Clone, Default, Deserialize, Serialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Widget {
    #[serde(deserialize_with = "or_default")]
    pub id: String,
    #[serde(deserialize_with = "or_default")]
    pub title: String,
    #[serde(deserialize_with = "or_default")]
    pub widget_type: String,
    pub config: Value,
}

#[derive(Clone, Default, Deserialize, Serialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Definition {
    #[serde(deserialize_with = "or_default")]
    schema_version: i64,
    #[serde(deserialize_with = "or_default")]
    pub widgets: Vec<Widget>,
}

pub fn check_version(version: i64) -> Result<()> {
    if matches!(version, 0 | 1) {
        return Ok(());
    }
    Err(validation(
        "Unsupported dashboard schemaVersion. This server supports schemaVersion 1.",
    ))
}

impl Definition {
    pub fn new(widgets: Vec<Widget>) -> Self {
        Self {
            schema_version: 1,
            widgets,
        }
    }

    /// The definition a client sent.
    pub fn read(definition: Value) -> Result<Self> {
        let broken = || validation("Invalid dashboard definition JSON.");
        if !definition.is_object() {
            return Err(broken());
        }
        let mut definition: Self = serde_json::from_value(definition).map_err(|_| broken())?;
        definition.check()?;
        Ok(definition)
    }

    /// A definition that is stored already, maybe by an older release.
    pub fn stored(text: &str) -> Result<Self> {
        if text.is_empty() {
            return Ok(Self::new(vec![]));
        }
        let mut definition: Self = serde_json::from_str(text).map_err(internal)?;
        check_version(definition.schema_version)?;
        definition.schema_version = 1;
        Ok(definition)
    }

    pub fn check(&mut self) -> Result<()> {
        self.complete()?;
        self.widgets.iter().try_for_each(Widget::check)
    }

    /// Fills in what a definition may leave out. Every widget gets an id of its own.
    pub fn complete(&mut self) -> Result<()> {
        check_version(self.schema_version)?;
        self.schema_version = 1;
        if self.widgets.len() > MAX_WIDGETS {
            return Err(validation("A dashboard can have at most 100 widgets."));
        }
        for widget in &mut self.widgets {
            widget.title = widget.title.trim().to_owned();
            widget.widget_type = match widget.widget_type.trim() {
                "" => "line_chart".to_owned(),
                named => named.to_owned(),
            };
        }
        self.complete_ids();
        Ok(())
    }

    pub fn complete_ids(&mut self) {
        let mut ids = HashSet::new();
        for widget in &mut self.widgets {
            while !is_id(&widget.id) || !ids.insert(widget.id.clone()) {
                widget.id = Widget::new_id();
            }
        }
    }
}

fn is_id(id: &str) -> bool {
    let allowed = |b: u8| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_');
    (1..=20).contains(&id.len()) && id.bytes().all(allowed)
}

impl Widget {
    pub fn new_id() -> String {
        format!("w_{}", &Uuid::new_v4().simple().to_string()[..8])
    }

    fn check(&self) -> Result<()> {
        if self.title.is_empty() {
            return Err(validation("Every widget needs a title."));
        }
        check_type(&self.widget_type)?;
        check_config(&self.widget_type, &self.config)
    }
}

pub fn check_type(widget_type: &str) -> Result<()> {
    if TYPES.contains(&widget_type) {
        return Ok(());
    }
    Err(validation(&format!(
        "Widget type must be one of: {}.",
        TYPES.join(", ")
    )))
}

/// The part of a widget's configuration that is checked. The rest belongs to the dashboard.
#[derive(Deserialize)]
struct Config {
    #[serde(default, deserialize_with = "or_default")]
    sources: Vec<Option<Source>>,
}

#[derive(Default, Deserialize)]
#[serde(default)]
struct Source {
    #[serde(rename = "type", deserialize_with = "or_default")]
    kind: String,
    #[serde(deserialize_with = "or_default")]
    name: String,
    #[serde(deserialize_with = "or_default")]
    query: String,
    #[serde(rename = "instant")]
    _instant: Option<bool>,
}

/// Whether a source of this type holds a query instead of the name of a metric.
pub fn is_query(source_type: &str) -> bool {
    matches!(source_type, "promql" | "logql" | "traceql")
}

pub fn check_config(widget_type: &str, config: &Value) -> Result<()> {
    if config.to_string().len() > MAX_CONFIG {
        return Err(validation("Widget configuration is too large."));
    }
    let broken = || validation("Invalid widget configuration.");
    if config.is_array() {
        return Err(broken());
    }
    let config = Option::<Config>::deserialize(config).map_err(|_| broken())?;
    let sources = config.map(|config| config.sources).unwrap_or_default();
    let mut shows_something = false;
    for source in sources.into_iter().flatten() {
        if !is_query(&source.kind) {
            shows_something |= !source.name.trim().is_empty();
            continue;
        }
        if matches!(widget_type, "rating_bar" | "breakdown_table") {
            return Err(validation(
                "Rating Bar and Breakdown Table widgets take metric sources only.",
            ));
        }
        match source.kind.as_str() {
            "logql" => query::validate_logql_widget(&source.query)?,
            "traceql" => query::validate_traceql_widget(&source.query)?,
            _ => query::validate_widget(&source.query)?,
        }
        shows_something = true;
    }
    if !shows_something {
        return Err(validation("Please select a Metric."));
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use serde_json::json;

    use super::*;

    #[test]
    fn every_widget_gets_an_id_of_its_own() {
        let widget = |id: &str| json!({"id": id, "title": " a ", "widgetType": null});
        let mut definition: Definition = serde_json::from_value(json!({
            "schemaVersion": null,
            "widgets": [widget("a"), widget("a"), widget("not an id"), widget(&"x".repeat(21))],
        }))
        .unwrap();
        definition.complete().unwrap();
        let ids: HashSet<_> = definition.widgets.iter().map(|w| &w.id).collect();
        assert_eq!(ids.len(), 4);
        assert_eq!(definition.widgets[0].id, "a");
        assert_eq!(definition.widgets[0].title, "a");
        assert_eq!(definition.widgets[0].widget_type, "line_chart");
    }

    #[test]
    fn a_widget_shows_a_metric_or_a_query() {
        let check = |widget_type, config: Value| {
            check_config(widget_type, &config).map_err(|error| error.message().to_owned())
        };
        let metric = json!({"sources": [null, {"type": "metric", "name": "cpu"}]});
        let query = json!({"sources": [{"type": "promql", "query": "up"}]});
        assert!(check("rating_bar", metric).is_ok());
        assert!(check("line_chart", query.clone()).is_ok());
        assert!(check("rating_bar", query).is_err());
        for nothing in [
            Value::Null,
            json!({"sources": null}),
            json!({"sources": [{}]}),
        ] {
            let refused = check("table", nothing).unwrap_err();
            assert_eq!(refused, "Please select a Metric.");
        }
        for broken in [json!([]), json!({"sources": [{"name": 5}]})] {
            let refused = check("table", broken).unwrap_err();
            assert_eq!(refused, "Invalid widget configuration.");
        }
    }
}
