//! The Web Performance dashboard of browser projects.

use std::{collections::HashMap, mem, sync::LazyLock};

use super::{edit_installed, lock, template};
use crate::{
    Connection,
    models::dashboard::{Definition, Widget},
    services::dashboards::templates,
};

const TEMPLATE: &str = "browser-performance";

/// The widgets the dashboard first had. One that is still like this was never edited.
static ORIGINALS: LazyLock<Vec<Widget>> = LazyLock::new(|| {
    serde_json::from_str(include_str!("web_performance_v1.json")).expect("valid widgets")
});

/// Gives the dashboard to browser projects from before it existed.
pub fn add_dashboards(db: &Connection) -> anyhow::Result<usize> {
    let projects = db
        .prepare(
            "SELECT id,organization_id,name FROM projects
            WHERE organization_id IS NOT NULL
                AND framework IN ('react','svelte','vuejs','jquery')
            ORDER BY organization_id,id",
        )?
        .query_map([], |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)))?
        .collect::<rusqlite::Result<Vec<(String, i64, String)>>>()?;
    let mut added = 0;
    for (project, organization, name) in &projects {
        lock(db, &format!("824738,{organization}"))?;
        let shows_it = db
            .prepare(
                "SELECT 1 FROM dashboards d JOIN project_dashboards p ON p.dashboard_id=d.id
                WHERE p.project_id=? AND d.template_key=?",
            )?
            .exists([project.as_str(), TEMPLATE])?;
        if !shows_it {
            templates::add(db, *organization, project, name, TEMPLATE)?;
            added += 1;
        }
    }
    Ok(added)
}

/// Moves the widgets nobody edited from averages to the percentiles the template shows now.
pub fn show_percentiles(db: &Connection) -> anyhow::Result<usize> {
    let Some(template) = template(db, TEMPLATE)? else {
        return Ok(0);
    };
    edit_installed(db, TEMPLATE, |dashboard| {
        update(dashboard, &template.widgets)
    })
}

/// A dashboard nobody edited becomes the template. Widgets keep their ids, by which homepages show them.
fn update(dashboard: &mut Definition, template: &[Widget]) -> bool {
    let widgets = &mut dashboard.widgets;
    if widgets.len() == ORIGINALS.len() && widgets.iter().all(is_original) {
        let mut ids: HashMap<_, _> = widgets
            .iter()
            .map(|widget| (current_title(&widget.title), widget.id.clone()))
            .collect();
        let current = template.iter().map(|widget| Widget {
            id: ids
                .remove(widget.title.as_str())
                .filter(|id| !id.is_empty())
                .unwrap_or_else(Widget::new_id),
            ..widget.clone()
        });
        *widgets = current.collect();
        return true;
    }
    let mut changed = false;
    for widget in widgets.iter_mut().filter(|widget| is_original(widget)) {
        let title = current_title(&widget.title);
        if let Some(current) = template.iter().find(|widget| widget.title == title) {
            *widget = Widget {
                id: mem::take(&mut widget.id),
                ..current.clone()
            };
            changed = true;
        }
    }
    changed
}

fn is_original(widget: &Widget) -> bool {
    ORIGINALS.iter().any(|original| {
        original.title == widget.title
            && original.widget_type == widget.widget_type
            && original.config == widget.config
    })
}

/// What the template calls an original widget now.
fn current_title(title: &str) -> &str {
    match title {
        "Poor LCP Page Views" => "LCP Ratings",
        _ => title.strip_suffix(" (ms)").unwrap_or(title),
    }
}

#[cfg(test)]
mod tests {
    use serde_json::json;

    use super::*;

    fn widget(title: &str) -> Widget {
        Widget {
            id: Widget::new_id(),
            title: title.into(),
            widget_type: "line_chart".into(),
            config: json!({"sources": [{"name": "p75"}]}),
        }
    }

    fn originals() -> Vec<Widget> {
        let with_id = |widget: &Widget| Widget {
            id: Widget::new_id(),
            ..widget.clone()
        };
        ORIGINALS.iter().map(with_id).collect()
    }

    fn template() -> Vec<Widget> {
        ["Largest Contentful Paint", "LCP Ratings", "New Widget"]
            .map(widget)
            .into()
    }

    #[test]
    fn a_dashboard_nobody_edited_becomes_the_template() {
        let originals = originals();
        let mut dashboard = Definition::new(originals.clone());
        assert!(update(&mut dashboard, &template()));
        let ids: Vec<_> = dashboard.widgets.iter().map(|w| w.id.as_str()).collect();
        assert_eq!(ids[..2], [&originals[0].id, &originals[5].id]);
        assert_eq!(ids.len(), 3);
        assert!(ids[2].starts_with("w_"));
    }

    #[test]
    fn an_edited_dashboard_keeps_what_is_its_own() {
        let first = originals().swap_remove(0);
        let mut dashboard = Definition::new(vec![first.clone(), widget("Mine")]);
        assert!(update(&mut dashboard, &template()));
        assert_eq!(dashboard.widgets[0].title, "Largest Contentful Paint");
        assert_eq!(dashboard.widgets[0].id, first.id);
        assert_eq!(dashboard.widgets[1].title, "Mine");
        assert!(!update(&mut dashboard, &template()));
    }
}
