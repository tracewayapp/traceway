//! Logic that several callers share and that is neither HTTP nor SQL.

pub mod captcha;
pub mod credentials;
pub mod dashboards;
pub mod fingerprint;
pub mod grafana;
pub mod issue_owner;
pub mod mail;
pub mod metric_query;
pub mod names;
pub mod oauth;
pub mod origin;
pub mod password;
pub mod project_access;
pub mod projects;
pub mod recordings;
pub mod registration;
pub mod sso;
pub mod token_usage;
