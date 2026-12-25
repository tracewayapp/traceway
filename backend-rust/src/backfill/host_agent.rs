//! The dashboard of the OpenTelemetry host agent. Its first widgets drew metrics the agent does not
//! send that way.

use std::collections::HashMap;

use serde_json::{Value, json};

use super::{edit_installed, template};
use crate::{Connection, controllers::dashboards::Definition};

const TEMPLATE: &str = "traceway-otel-agent";
const FILESYSTEM: &str = "system.filesystem.utilization";

/// Gives every widget nobody edited the sources the template has now.
pub fn update_sources(db: &Connection) -> anyhow::Result<usize> {
    let Some(template) = template(db, TEMPLATE)? else {
        return Ok(0);
    };
    let current = sources_by_metric(&template);
    edit_installed(db, TEMPLATE, |dashboard| {
        replace_sources(dashboard, |sources| {
            current.get(first_metric(sources)?).copied()
        })
    })
}

/// A later template asked for a state of the filesystem that its metric does not have.
pub fn fix_filesystem(db: &Connection) -> anyhow::Result<usize> {
    let Some(template) = template(db, TEMPLATE)? else {
        return Ok(0);
    };
    let current = sources_by_metric(&template);
    edit_installed(db, TEMPLATE, |dashboard| {
        replace_sources(dashboard, |sources| {
            let current = current.get(FILESYSTEM).copied();
            current.filter(|_| *sources == broken())
        })
    })
}

fn broken() -> Value {
    json!([{
        "type": "metric",
        "name": FILESYSTEM,
        "aggregation": "max",
        "tagFilters": {"state": "used"},
        "groupBy": "server_name",
        "label": "Used",
    }])
}

/// The sources of the template's widgets, by the metric that is drawn first.
fn sources_by_metric(template: &Definition) -> HashMap<&str, &Value> {
    let sources = template.widgets.iter().filter_map(|widget| {
        let sources = widget.config.get("sources")?;
        let metric = sources.get(0)?.get("name")?.as_str()?;
        (!metric.is_empty()).then_some((metric, sources))
    });
    sources.collect()
}

/// The metric of a widget as the first template had them: its average and nothing else.
fn first_metric(sources: &Value) -> Option<&str> {
    let [Value::Object(source)] = sources.as_array()?.as_slice() else {
        return None;
    };
    let is_plain = source.iter().all(|(key, value)| match key.as_str() {
        "type" | "name" => true,
        "aggregation" => value.is_null() || value == "" || value == "avg",
        _ => false,
    });
    source.get("name")?.as_str().filter(|_| is_plain)
}

/// Exchanges the sources `find` has others for, and tells whether there were any.
fn replace_sources<'a>(
    dashboard: &mut Definition,
    find: impl Fn(&Value) -> Option<&'a Value>,
) -> bool {
    let mut changed = false;
    for widget in &mut dashboard.widgets {
        let Some(sources) = widget.config.get_mut("sources") else {
            continue;
        };
        if let Some(current) = find(sources).filter(|current| *current != sources) {
            *sources = current.clone();
            changed = true;
        }
    }
    changed
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::controllers::dashboards::Widget;

    fn dashboard(configs: impl IntoIterator<Item = Value>) -> Definition {
        let widgets = configs.into_iter().map(|config| Widget {
            config,
            ..Default::default()
        });
        Definition::new(widgets.collect())
    }

    #[test]
    fn only_widgets_nobody_edited_are_updated() {
        const CPU: &str = "system.cpu.utilization";
        let template = dashboard([json!({"sources": [
            {"type": "metric", "name": CPU, "aggregation": "avg", "complement": true},
        ]})]);
        let current = sources_by_metric(&template);
        let mut installed = dashboard([
            json!({"sources": [{"type": "metric", "name": CPU}], "unit": "%"}),
            json!({"sources": [{"type": "metric", "name": CPU, "label": "mine"}]}),
            json!({"sources": [{"name": CPU, "aggregation": "max"}]}),
            json!([]),
        ]);
        let mut update = || {
            replace_sources(&mut installed, |sources| {
                current.get(first_metric(sources)?).copied()
            })
        };
        assert!(update());
        assert!(!update());
        let [updated, labelled, largest, _] = &installed.widgets[..] else {
            panic!("a widget is gone");
        };
        assert_eq!(updated.config["sources"][0]["complement"], true);
        assert_eq!(updated.config["unit"], "%");
        assert_eq!(labelled.config["sources"][0]["label"], "mine");
        assert_eq!(largest.config["sources"][0]["aggregation"], "max");
    }

    #[test]
    fn the_filesystem_widget_is_found_by_its_sources() {
        let mut stored = broken();
        let text = stored.to_string();
        assert!(text.contains("tagFilters"));
        stored[0]["label"] = "Disk".into();
        assert_ne!(stored, broken());
        assert_eq!(serde_json::from_str::<Value>(&text).unwrap(), broken());
    }
}
