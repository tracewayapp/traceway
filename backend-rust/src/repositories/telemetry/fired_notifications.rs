//! The history of the notifications that were sent.

use super::store::fired_notifications::{matches, patterns};
use crate::{
    db::telemetry::{self, params, params_from_iter},
    error::Result,
    models::{
        fired_notification::{FiredFilter, FiredNotification},
        message::Message,
        page::Page,
    },
    time::{display_date, stamp},
};

/// What a line of the history consists of.
pub struct NewFired<'a> {
    pub project: &'a str,
    pub rule: i64,
    pub channel_type: &'a str,
    pub channel_name: &'a str,
    pub message: &'a Message,
    pub status: &'a str,
    pub error: &'a str,
}

pub fn insert(db: &telemetry::Connection, new: &NewFired, at: &str) -> Result<()> {
    let message = new.message;
    db.execute(
        "INSERT INTO fired_notifications(project_id,rule_id,rule_type,rule_name,channel_type,channel_name,
        severity,subject,body,status,error_message,url,fired_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
        params![
            new.project,
            new.rule,
            message.rule_type,
            message.rule_name,
            new.channel_type,
            new.channel_name,
            message.severity.as_str(),
            message.subject,
            message.body,
            new.status,
            new.error,
            message.url,
            at
        ],
    )?;
    Ok(())
}

/// A page of the notifications that match `filter`, the newest first, and how many there are.
pub fn list(
    db: &telemetry::Connection,
    project: &str,
    filter: &FiredFilter,
    page: Page,
) -> Result<(Vec<FiredNotification>, i64)> {
    let mut rows = "FROM fired_notifications WHERE project_id=?1".to_owned();
    let mut values = vec![project.to_owned()];
    if let Some(from) = filter.from {
        values.push(stamp(from));
        rows += &format!(" AND fired_at>=?{}", values.len());
    }
    if let Some(to) = filter.to {
        values.push(stamp(to));
        rows += &format!(" AND fired_at<=?{}", values.len());
    }
    if !filter.search.is_empty() {
        let mut conditions = vec![];
        for pattern in patterns(&filter.search) {
            values.push(pattern);
            let columns = ["rule_name", "channel_name", "subject"];
            conditions.extend(columns.map(|column| matches(column, values.len())));
        }
        rows += &format!(" AND ({})", conditions.join(" OR "));
    }
    let total = db.query_row(
        &format!("SELECT count(*) {rows}"),
        params_from_iter(values.iter()),
        |row| row.get(0),
    )?;
    let fired = db
        .prepare(&format!(
            "SELECT * {rows} ORDER BY fired_at DESC LIMIT {} OFFSET {}",
            page.size(),
            page.offset()
        ))?
        .query_map(params_from_iter(values.iter()), |row| {
            Ok(FiredNotification {
                rule_id: row.get("rule_id")?,
                rule_type: row.get("rule_type")?,
                rule_name: row.get("rule_name")?,
                channel_type: row.get("channel_type")?,
                channel_name: row.get("channel_name")?,
                severity: row.get("severity")?,
                subject: row.get("subject")?,
                body: row.get("body")?,
                status: row.get("status")?,
                error_message: row.get("error_message")?,
                url: row.get("url")?,
                created_at: display_date(row.get("fired_at")?),
            })
        })?
        .collect::<telemetry::Result<_>>()?;
    Ok((fired, total))
}

/// When each rule last sent a notification.
pub fn last_sent(db: &telemetry::Connection) -> Result<Vec<(i64, String)>> {
    let sent = db
        .prepare(
            "SELECT rule_id,max(fired_at) FROM fired_notifications
            WHERE status='sent' GROUP BY rule_id",
        )?
        .query_map(params![], |r| Ok((r.get(0)?, r.get(1)?)))?
        .collect::<telemetry::Result<_>>()?;
    Ok(sent)
}
