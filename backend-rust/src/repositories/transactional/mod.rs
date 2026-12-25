//! The main database: accounts, projects and settings. SQLite and PostgreSQL understand the same
//! statements here, so each is written once.

pub mod notification_channels;
pub mod notification_rule_firings;
pub mod notification_rule_states;
pub mod notification_rules;
pub mod outbox;
pub mod page_notifications;
pub mod pages;
pub mod saved_filters;
pub mod slos;
