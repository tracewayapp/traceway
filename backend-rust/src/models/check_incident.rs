//! Incidents: outages that monitors found, and those that somebody recorded on a status page.

use chrono::{DateTime, Utc};
use serde::Serialize;

use super::status_page::StatusPage;
use crate::{error::Result, time::date};

/// One that a monitor found has a `check_id`, one that somebody recorded has a `status_page_id`.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Incident {
    pub id: i64,
    pub check_id: Option<i64>,
    pub project_id: Option<String>,
    pub status_page_id: Option<i64>,
    pub title: String,
    pub started_at: String,
    pub resolved_at: Option<String>,
    pub error_message: String,
}

impl Incident {
    /// Whether somebody recorded it.
    pub fn is_manual(&self) -> bool {
        self.status_page_id.is_some()
    }
}

/// An incident in a list.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Entry {
    #[serde(flatten)]
    pub incident: Incident,
    pub check_name: Option<String>,
    pub status_page_name: Option<String>,
    pub updates_count: i64,
    pub post_mortem_id: Option<i64>,
}

impl Entry {
    /// Whether a status page shows it.
    pub fn is_on(&self, page: &StatusPage) -> bool {
        let of_check = |check| page.checks().any(|shown| shown == check);
        self.incident.status_page_id == Some(page.id)
            || self.incident.check_id.is_some_and(of_check)
    }

    pub fn matches(&self, search: &str) -> bool {
        let name = |name: &Option<String>| name.as_deref().unwrap_or_default().to_lowercase();
        let Incident {
            title,
            error_message,
            ..
        } = &self.incident;
        title.to_lowercase().contains(search)
            || error_message.to_lowercase().contains(search)
            || name(&self.check_name).contains(search)
            || name(&self.status_page_name).contains(search)
    }

    pub fn overlaps(&self, from: Option<DateTime<Utc>>, to: Option<DateTime<Utc>>) -> Result<bool> {
        let Incident {
            started_at,
            resolved_at,
            ..
        } = &self.incident;
        if let Some(to) = to
            && date(started_at)? > to
        {
            return Ok(false);
        }
        Ok(match (from, resolved_at) {
            (Some(from), Some(end)) => date(end)? >= from,
            _ => true,
        })
    }
}

/// An incident on the page of the monitor that found it.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CheckIncident {
    pub id: i64,
    pub check_id: i64,
    pub project_id: Option<String>,
    pub status_page_id: Option<i64>,
    pub title: String,
    pub started_at: String,
    pub resolved_at: Option<String>,
    pub error_message: String,
    pub updates_count: i64,
    pub post_mortem_id: Option<i64>,
}
