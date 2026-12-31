//! Dashboards: tabs of widgets, the templates they are made from, and the widgets on a homepage.

use serde::{Deserialize, Serialize};
use serde_json::Value;

use crate::json::or_default;

/// A dashboard as it is stored: an organization owns it, and projects show it.
pub struct Dashboard {
    pub id: i64,
    pub organization: i64,
    pub name: String,
    pub description: String,
    pub template_key: Option<String>,
    pub created_at: String,
    pub updated_at: String,
    pub definition: Definition,
}

/// A dashboard that is not stored yet.
pub struct Draft {
    pub organization: i64,
    pub name: String,
    pub description: String,
    pub template_key: Option<String>,
    pub definition: Definition,
}

/// What a dashboard shows: its widgets, as they are stored and exchanged.
#[derive(Clone, Default, Deserialize, Serialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Definition {
    #[serde(deserialize_with = "or_default")]
    pub schema_version: i64,
    #[serde(deserialize_with = "or_default")]
    pub widgets: Vec<Widget>,
}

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

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Summary {
    id: i64,
    name: String,
    description: String,
    organization_id: i64,
    template_key: Option<String>,
}

/// A dashboard as a file, which other organizations and servers import.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Export {
    schema_version: i64,
    name: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    description: String,
    widgets: Vec<Widget>,
}

impl Definition {
    pub fn new(widgets: Vec<Widget>) -> Self {
        Self {
            schema_version: 1,
            widgets,
        }
    }
}

impl Dashboard {
    pub fn summary(self) -> Summary {
        Summary {
            id: self.id,
            name: self.name,
            description: self.description,
            organization_id: self.organization,
            template_key: self.template_key,
        }
    }

    pub fn export(self) -> Export {
        Export {
            schema_version: 1,
            name: self.name,
            description: self.description,
            widgets: self.definition.widgets,
        }
    }
}

/// A ready-made dashboard, which an organization installs as its own.
pub struct Template {
    pub key: String,
    pub name: String,
    pub description: String,
    pub category: String,
    pub definition: String,
}

/// A widget on the homepage of a project.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct HomeWidget {
    pub id: i64,
    pub dashboard_id: i64,
    pub widget_id: String,
    pub title: String,
    pub widget_type: String,
    pub config: Value,
    pub home_position: i64,
    pub home_col_span: i64,
    pub home_size: String,
}

/// Where a widget is on the homepage of a project, and how large.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct StarredWidget {
    pub id: i64,
    pub project_id: String,
    pub dashboard_id: i64,
    pub widget_id: String,
    pub position: i64,
    pub col_span: i64,
    pub size: String,
    pub created_at: String,
}
