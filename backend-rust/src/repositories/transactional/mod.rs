//! The main database: accounts, projects and settings. SQLite and PostgreSQL understand the same
//! statements here, so each is written once.

pub mod metric_registry;
pub mod pages;
pub mod saved_filters;
