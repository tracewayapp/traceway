//! The main database: accounts, projects and settings. SQLite and PostgreSQL understand the same
//! statements here, so each is written once.

pub mod agent_write_events;
pub mod dashboard_templates;
pub mod dashboards;
pub mod notification_channels;
pub mod notification_rule_firings;
pub mod notification_rule_states;
pub mod notification_rules;
pub mod oncall_schedules;
pub mod organizations;
pub mod outbox;
pub mod page_notifications;
pub mod pages;
pub mod personal_access_tokens;
pub mod project_user_roles;
pub mod projects;
pub mod refresh_tokens;
pub mod saved_filters;
pub mod slos;
pub mod starred_dashboard_widgets;
