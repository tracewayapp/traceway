//! The main database: accounts, projects and settings. SQLite and PostgreSQL understand the same
//! statements here, so each is written once.

pub mod dashboard_templates;
pub mod dashboards;
pub mod metric_registry;
pub mod organizations;
pub mod pages;
pub mod projects;
pub mod saved_filters;
pub mod starred_dashboard_widgets;
