//! The main database: accounts, projects and settings. SQLite and PostgreSQL understand the same
//! statements here, so each is written once.

pub mod agent_write_events;
pub mod dashboard_templates;
pub mod dashboards;
pub mod invitations;
pub mod oauth_sessions;
pub mod oncall_schedules;
pub mod organizations;
pub mod pages;
pub mod personal_access_tokens;
pub mod project_user_roles;
pub mod projects;
pub mod refresh_tokens;
pub mod saved_filters;
pub mod setup_plans;
pub mod setup_tokens;
pub mod starred_dashboard_widgets;
pub mod user_preferences;
pub mod users;
