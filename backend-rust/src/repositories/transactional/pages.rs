//! On-call pages and the messages they send.

use std::collections::BTreeSet;

use rusqlite::{OptionalExtension, Result, params};
use serde_json::Value;

use crate::{
    Connection, Row,
    db::dialect::time_column,
    db::{
        dialect::{self, SKIP_LOCKED, params_from_iter},
        telemetry,
    },
    models::{
        oncall_page::{Page, PageFilter, Status},
        page,
    },
    time::{display_date, stamp},
};

/// The kinds of rules whose dedup key ends in the hash of an issue.
const ABOUT_ISSUES: [&str; 3] = ["new_error", "error_regression", "error_impact"];

fn read(row: &Row) -> Result<Page> {
    let time = |column: &str| {
        row.get::<_, Option<String>>(column)
            .map(|time| time.map(display_date))
    };
    let rule_type: String = row.get("rule_type")?;
    let key: String = row.get("dedup_key")?;
    let issue_hash = key
        .split_once('|')
        .filter(|_| ABOUT_ISSUES.contains(&rule_type.as_str()))
        .map(|(_, hash)| hash.to_owned());
    Ok(Page {
        id: row.get("id")?,
        organization_id: row.get("organization_id")?,
        project_id: row.get("project_id")?,
        policy_id: row.get("policy_id")?,
        policy_snapshot: row.get("policy_snapshot")?,
        rule_id: row.get("rule_id")?,
        rule_name: row.get("rule_name")?,
        rule_type,
        subject: row.get("subject")?,
        body: row.get("body")?,
        url: row.get("url")?,
        severity: row.get("severity")?,
        urgency: row.get("urgency")?,
        status: row.get("status")?,
        event_count: row.get("event_count")?,
        last_event_at: time("last_event_at")?,
        escalation_level: row.get("escalation_level")?,
        repeat_iteration: row.get("repeat_iteration")?,
        next_escalation_at: time("next_escalation_at")?,
        last_escalated_at: time("last_escalated_at")?,
        acknowledged_by: row.get("acknowledged_by")?,
        acknowledged_via: row.get("acknowledged_via")?,
        acknowledged_at: time("acknowledged_at")?,
        resolved_by: row.get("resolved_by")?,
        resolved_at: time("resolved_at")?,
        created_at: time("created_at")?,
        updated_at: time("updated_at")?,
        issue_hash: issue_hash.unwrap_or_default(),
        ..Page::default()
    })
}

/// `read` of a statement that also has the name of the project.
fn read_with_project(row: &Row) -> Result<Page> {
    let mut page = read(row)?;
    page.project_name = row.get("project_name")?;
    Ok(page)
}

pub fn find(db: &Connection, project: &str, id: i64) -> Result<Option<Page>> {
    db.query_row(
        "SELECT * FROM pages WHERE id=? AND project_id=?",
        params![id, project],
        read,
    )
    .optional()
}

/// The page a link was sent for, until it is resolved, and who got the link.
pub fn linked(db: &Connection, token_hash: &str) -> Result<Option<(Page, Option<i64>)>> {
    db.query_row(
        "SELECT p.*,n.user_id AS recipient,pr.name AS project_name FROM pages p
        JOIN page_notifications n ON n.page_id=p.id JOIN projects pr ON pr.id=p.project_id
        WHERE n.ack_token_hash=? AND p.status<>'resolved'",
        [token_hash],
        |row| Ok((read_with_project(row)?, row.get("recipient")?)),
    )
    .optional()
}

/// The condition of a list and its values.
struct Condition {
    text: String,
    values: Vec<String>,
}

impl Condition {
    fn of(filter: &PageFilter) -> Self {
        let mut condition = Self {
            text: "p.organization_id=?1".into(),
            values: vec![filter.organization.to_string()],
        };
        if let Some(project) = filter.project {
            condition.and("p.project_id=?", project.into());
        }
        if !filter.search.is_empty() {
            condition.and(
                "(lower(p.subject) LIKE ? ESCAPE '\\' OR lower(p.rule_name) LIKE ? ESCAPE '\\')",
                telemetry::like_pattern(filter.search),
            );
        }
        if let Some(from) = filter.from {
            condition.and("p.created_at>=?", time_column(&stamp(from)));
        }
        if let Some(to) = filter.to {
            condition.and("p.created_at<=?", time_column(&stamp(to)));
        }
        match filter.status {
            Status::Any => (),
            Status::Active => condition.text += " AND p.status<>'resolved'",
            Status::Open => condition.and("p.status=?", "open".into()),
            Status::Acknowledged => condition.and("p.status=?", "acknowledged".into()),
            Status::Resolved => condition.and("p.status=?", "resolved".into()),
        }
        condition
    }

    /// Adds a condition on `?`, which can refer to its value more than once.
    fn and(&mut self, condition: &str, value: String) {
        self.values.push(value);
        let place = format!("?{}", self.values.len());
        self.text += &format!(" AND {}", condition.replace('?', &place));
    }
}

/// A page of the pages that match `filter`, and how many there are.
pub fn list(db: &Connection, filter: &PageFilter, page: page::Page) -> Result<(Vec<Page>, usize)> {
    let Condition { text, values } = Condition::of(filter);
    let rows = format!("FROM pages p JOIN projects pr ON pr.id=p.project_id WHERE {text}");
    let total = db.query_row(
        &format!("SELECT count(*) {rows}"),
        params_from_iter(values.iter()),
        |row| row.get(0),
    )?;
    let pages = db
        .prepare(&format!(
            "SELECT p.*,pr.name AS project_name {rows} ORDER BY p.created_at DESC,p.id DESC
            LIMIT {} OFFSET {}",
            page.size(),
            page.offset()
        ))?
        .query_map(params_from_iter(values.iter()), read_with_project)?
        .collect::<Result<_>>()?;
    Ok((pages, total))
}

pub fn open(db: &Connection, project: &str) -> Result<i64> {
    db.query_row(
        "SELECT count(*) FROM pages WHERE project_id=? AND status='open'",
        [project],
        |row| row.get(0),
    )
}

pub fn open_in_organization(db: &Connection, org: i64) -> Result<i64> {
    db.query_row(
        "SELECT count(*) FROM pages WHERE organization_id=? AND status='open'",
        [org],
        |row| row.get(0),
    )
}

/// How many unresolved pages are about these issues.
pub fn count_for_issues(db: &Connection, project: &str, hashes: &BTreeSet<&String>) -> Result<i64> {
    let kinds = ABOUT_ISSUES.map(|kind| format!("'{kind}'")).join(",");
    let mut count = db.prepare(&format!(
        "SELECT count(*) FROM pages WHERE project_id=? AND status<>'resolved' AND rule_type IN ({kinds})
        AND dedup_key LIKE ? ESCAPE '\\'"
    ))?;
    let mut pages = 0;
    for hash in hashes {
        let pattern = telemetry::like_pattern(&format!("|{hash}"));
        let pattern = pattern.strip_suffix('%').unwrap_or(&pattern);
        pages += count.query_row(params![project, pattern], |row| row.get::<_, i64>(0))?;
    }
    Ok(pages)
}

/// Returns whether the page was open.
pub fn acknowledge(
    db: &Connection,
    id: i64,
    user: Option<i64>,
    via: &str,
    at: &str,
) -> Result<bool> {
    let changed = db.execute(
        "UPDATE pages SET status='acknowledged',acknowledged_by=?,acknowledged_at=?2,next_escalation_at=NULL,
        updated_at=?2,acknowledged_via=?3 WHERE id=?4 AND status='open'",
        params![user, time_column(at), via, id],
    )?;
    Ok(changed == 1)
}

/// Returns whether the page was unresolved.
pub fn resolve(db: &Connection, id: i64, user: Option<i64>, at: &str) -> Result<bool> {
    let changed = db.execute(
        "UPDATE pages SET status='resolved',resolved_by=?,resolved_at=?2,next_escalation_at=NULL,updated_at=?2
        WHERE id=?3 AND status<>'resolved'",
        params![user, time_column(at), id],
    )?;
    Ok(changed == 1)
}

/// Resolves the pages that alerts on the issue `hash` opened, stops what they still would send, and
/// says how many there were.
pub fn resolve_for_issue(
    db: &Connection,
    project: &str,
    hash: &str,
    user: i64,
    at: &str,
) -> Result<usize> {
    let pattern = telemetry::like_pattern(&format!("|{hash}"));
    let pattern = pattern.strip_suffix('%').unwrap_or(&pattern);
    let pages = db
        .prepare_cached(
            "UPDATE pages SET status='resolved',resolved_by=?1,resolved_at=?2,next_escalation_at=NULL,updated_at=?2
            WHERE project_id=?3 AND status<>'resolved' AND rule_type IN ('new_error','error_regression')
            AND dedup_key LIKE ?4 ESCAPE '\\' RETURNING id",
        )?
        .query_map(params![user, time_column(at), project, pattern], |row| row.get(0))?
        .collect::<Result<Vec<i64>>>()?;
    for page in &pages {
        let notifications = db
            .prepare_cached(
                "UPDATE notification_outbox SET status='cancelled',sent_at=?
                WHERE cancel_key=? AND status IN ('pending','sending') RETURNING page_notification_id",
            )?
            .query_map(params![time_column(at), format!("page:{page}")], |row| row.get(0))?
            .collect::<Result<Vec<Option<i64>>>>()?;
        for id in notifications.into_iter().flatten() {
            db.prepare_cached(
                "UPDATE page_notifications SET status='cancelled',sent_at=? WHERE id=? AND status='pending'",
            )?
            .execute(params![time_column(at), id])?;
        }
    }
    Ok(pages.len())
}

/// The unresolved page with this dedup key.
pub fn unresolved(db: &Connection, project: &str, key: &str) -> Result<Option<i64>> {
    db.query_row(
        "SELECT id FROM pages WHERE dedup_key=? AND project_id=? AND status<>'resolved'",
        params![key, project],
        |row| row.get(0),
    )
    .optional()
}

/// Counts another alert on the unresolved page with this dedup key. Returns whether there is one.
pub fn join(db: &Connection, key: &str, at: &str) -> Result<bool> {
    let joined = db.execute(
        "UPDATE pages SET event_count=event_count+1,last_event_at=?,updated_at=?1
        WHERE dedup_key=? AND status<>'resolved'",
        params![time_column(at), key],
    )?;
    Ok(joined > 0)
}

/// What an alert opens a page with.
pub struct NewPage<'a> {
    pub organization: i64,
    pub project: &'a str,
    pub policy: i64,
    pub policy_snapshot: &'a Value,
    pub rule: i64,
    pub rule_name: &'a str,
    pub rule_type: &'a str,
    pub subject: &'a str,
    pub body: &'a str,
    pub url: &'a str,
    pub severity: &'a str,
    pub urgency: &'a str,
    pub dedup_key: &'a str,
}

/// Opens a page, or joins the one that another server opened meanwhile. Returns how many alerts it has
/// and its id.
pub fn insert(db: &Connection, new: &NewPage, at: &str) -> Result<(i64, i64)> {
    db.query_row(
        "INSERT INTO pages(organization_id,project_id,policy_id,policy_snapshot,rule_id,rule_name,rule_type,
            subject,body,url,severity,urgency,dedup_key,last_event_at,next_escalation_at,created_at,updated_at)
        VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?14,?14,?14)
        ON CONFLICT(dedup_key) WHERE status<>'resolved' DO UPDATE SET event_count=pages.event_count+1,
            last_event_at=excluded.last_event_at,updated_at=excluded.updated_at
        RETURNING event_count,id",
        params![
            new.organization,
            new.project,
            new.policy,
            new.policy_snapshot,
            new.rule,
            new.rule_name,
            new.rule_type,
            new.subject,
            new.body,
            new.url,
            new.severity,
            new.urgency,
            new.dedup_key,
            time_column(at)
        ],
        |row| Ok((row.get(0)?, row.get(1)?)),
    )
}

/// What the test button of a channel opens a page with.
pub struct NewTestPage<'a> {
    pub organization: i64,
    pub project: &'a str,
    pub policy: i64,
    pub policy_snapshot: &'a Value,
    pub subject: &'a str,
    pub body: &'a str,
    pub urgency: &'a str,
    pub dedup_key: &'a str,
}

/// Opens a test page. Returns `false` when the last one is unresolved.
pub fn insert_test(db: &Connection, new: &NewTestPage, at: &str) -> Result<bool> {
    let opened = db.execute(
        "INSERT INTO pages(organization_id,project_id,policy_id,policy_snapshot,rule_name,rule_type,subject,
            body,url,severity,urgency,dedup_key,last_event_at,next_escalation_at,created_at,updated_at)
        VALUES(?,?,?,?,'Channel test','test',?,?,'','info',?,?,?9,?9,?9,?9)
        ON CONFLICT(dedup_key) WHERE status<>'resolved' DO NOTHING",
        params![
            new.organization,
            new.project,
            new.policy,
            new.policy_snapshot,
            new.subject,
            new.body,
            new.urgency,
            new.dedup_key,
            time_column(at)
        ],
    )?;
    Ok(opened > 0)
}

/// Lets one server at a time escalate.
pub fn lock_escalation(tx: &Connection) -> Result<()> {
    dialect::take_turn(tx, "SELECT pg_advisory_xact_lock(824737002)", &[])
}

/// The pages that are due to their next step.
pub fn due(db: &Connection, at: &str) -> Result<Vec<i64>> {
    db.prepare(
        "SELECT id FROM pages WHERE status='open' AND next_escalation_at<=?
        ORDER BY next_escalation_at,id",
    )?
    .query_map([time_column(at)], |row| row.get(0))?
    .collect()
}

/// The page, if it is still due and no other server is busy with it.
pub fn claim_due(tx: &Connection, id: i64, at: &str) -> Result<Option<Page>> {
    tx.query_row(
        &format!(
            "SELECT * FROM pages WHERE id=? AND status='open' AND next_escalation_at<=?{SKIP_LOCKED}"
        ),
        params![id, time_column(at)],
        read,
    )
    .optional()
}

/// Ends the escalation of a page that has no step left.
pub fn stop_escalation(tx: &Connection, id: i64, at: &str) -> Result<()> {
    tx.execute(
        "UPDATE pages SET next_escalation_at=NULL,updated_at=? WHERE id=?",
        params![time_column(at), id],
    )?;
    Ok(())
}

/// Stores which step a page reached at `at`, in which round, and when the next one is due.
pub fn set_step(
    tx: &Connection,
    id: i64,
    (level, iteration): (i64, i64),
    next: Option<&str>,
    at: &str,
) -> Result<()> {
    tx.execute(
        "UPDATE pages SET escalation_level=?,repeat_iteration=?,next_escalation_at=?,last_escalated_at=?,
        updated_at=?4 WHERE id=?5",
        params![level, iteration, next.map(time_column), time_column(at), id],
    )?;
    Ok(())
}
