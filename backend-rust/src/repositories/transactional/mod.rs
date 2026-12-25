//! The main database: accounts, projects and settings. SQLite and PostgreSQL understand the same
//! statements here, so each is written once.

pub mod agent_write_events;
pub mod check_incidents;
pub mod check_runs;
pub mod dashboard_templates;
pub mod dashboards;
pub mod escalation_policies;
pub mod incident_updates;
pub mod invitations;
pub mod metric_registry;
pub mod named;
pub mod notification_channels;
pub mod oauth_sessions;
pub mod oncall_overrides;
pub mod oncall_schedules;
pub mod organizations;
pub mod page_notifications;
pub mod pages;
pub mod personal_access_tokens;
pub mod post_mortems;
pub mod project_user_roles;
pub mod projects;
pub mod refresh_tokens;
pub mod saved_filters;
pub mod sdk_config;
pub mod setup_plans;
pub mod setup_tokens;
pub mod starred_dashboard_widgets;
pub mod status_pages;
pub mod synthetic_checks;
pub mod synthetic_runners;
pub mod teams;
pub mod user_contact_methods;
pub mod user_notification_rules;
pub mod user_preferences;
pub mod users;
