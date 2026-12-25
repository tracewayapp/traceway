//! Alert rules: as the dashboard edits them, and as the server looks at them.

use rusqlite::{OptionalExtension, Result, params};
use serde_json::Value;

use crate::{
    Connection, Row,
    db::dialect::{EDIT_LOCK, EDIT_LOCK_OF_R, config_column, time_column},
    models::{
        message::Severity,
        notification_rule::{Channel, Kind, NotificationRule, Rule, RuleChannel},
    },
    time::{display_date, now},
};

fn read_stored(row: &Row) -> Result<NotificationRule> {
    Ok(NotificationRule {
        id: row.get("id")?,
        project_id: row.get("project_id")?,
        channel_id: row.get("channel_id")?,
        name: row.get("name")?,
        rule_type: row.get("rule_type")?,
        config: row.get("config")?,
        enabled: row.get("enabled")?,
        cooldown_minutes: row.get("cooldown_minutes")?,
        severity: row.get("severity")?,
        snoozed_until: row
            .get::<_, Option<String>>("snoozed_until")?
            .map(display_date),
        created_by: row.get("created_by")?,
        created_at: display_date(row.get("created_at")?),
        updated_at: display_date(row.get("updated_at")?),
        channel: None,
    })
}

/// The rules of a project with their channels.
pub fn list(db: &Connection, project: &str) -> Result<Vec<NotificationRule>> {
    db.prepare(
        "SELECT r.*,c.name AS channel_name,c.channel_type FROM notification_rules r
        JOIN notification_channels c ON c.id=r.channel_id AND c.project_id=r.project_id
        WHERE r.project_id=? ORDER BY r.created_at DESC,r.id DESC",
    )?
    .query_map([project], |row| {
        let channel = RuleChannel {
            channel_name: row.get("channel_name")?,
            channel_type: row.get("channel_type")?,
        };
        Ok(NotificationRule {
            channel: Some(channel),
            ..read_stored(row)?
        })
    })?
    .collect()
}

/// Reads a rule to change it. Until the transaction ends nobody else can.
pub fn lock(tx: &Connection, project: &str, id: i64) -> Result<Option<NotificationRule>> {
    tx.query_row(
        &format!("SELECT * FROM notification_rules WHERE project_id=? AND id=?{EDIT_LOCK}"),
        params![project, id],
        read_stored,
    )
    .optional()
}

/// What of a rule can be edited.
pub struct RuleEdit<'a> {
    pub name: &'a str,
    pub channel: i64,
    pub rule_type: &'a str,
    pub config: &'a Value,
    pub severity: &'a str,
    pub cooldown_minutes: i64,
}

/// Stores a rule and returns its id.
pub fn insert(
    db: &Connection,
    project: &str,
    edit: &RuleEdit,
    created_by: i64,
    at: &str,
) -> Result<i64> {
    db.query_row(
        "INSERT INTO notification_rules(project_id,name,channel_id,rule_type,config,severity,
            cooldown_minutes,created_by,created_at,updated_at)
        VALUES(?,?,?,?,?,?,?,?,?,?9) RETURNING id",
        params![
            project,
            edit.name,
            edit.channel,
            edit.rule_type,
            config_column(edit.config),
            edit.severity,
            edit.cooldown_minutes,
            created_by,
            time_column(at)
        ],
        |row| row.get(0),
    )
}

pub fn update(db: &Connection, id: i64, edit: &RuleEdit, at: &str) -> Result<()> {
    db.execute(
        "UPDATE notification_rules SET name=?,channel_id=?,rule_type=?,config=?,severity=?,
        cooldown_minutes=?,updated_at=? WHERE id=?",
        params![
            edit.name,
            edit.channel,
            edit.rule_type,
            config_column(edit.config),
            edit.severity,
            edit.cooldown_minutes,
            time_column(at),
            id
        ],
    )?;
    Ok(())
}

pub fn set_enabled(db: &Connection, id: i64, enabled: bool, at: &str) -> Result<()> {
    db.execute(
        "UPDATE notification_rules SET enabled=?,updated_at=? WHERE id=?",
        params![enabled, time_column(at), id],
    )?;
    Ok(())
}

/// Silences a rule until a time, or wakes it up.
pub fn snooze(db: &Connection, id: i64, until: Option<&str>, at: &str) -> Result<()> {
    db.execute(
        "UPDATE notification_rules SET snoozed_until=?,updated_at=? WHERE id=?",
        params![until.map(time_column), time_column(at), id],
    )?;
    Ok(())
}

pub fn delete(db: &Connection, id: i64) -> Result<()> {
    db.execute("DELETE FROM notification_rules WHERE id=?", [id])?;
    Ok(())
}

/// Forgets what a rule was firing about.
pub fn clear_state(db: &Connection, id: i64) -> Result<()> {
    for table in ["notification_rule_firing", "notification_rule_states"] {
        db.execute(&format!("DELETE FROM {table} WHERE rule_id=?"), [id])?;
    }
    Ok(())
}

const RULES: &str =
    "SELECT r.id,r.project_id,r.rule_type,r.name,r.severity,r.cooldown_minutes,r.config,
    r.updated_at,c.channel_type,CAST(c.config AS TEXT),c.name,p.name
    FROM notification_rules r
    JOIN notification_channels c ON c.id=r.channel_id AND c.project_id=r.project_id
    JOIN projects p ON p.id=r.project_id";

/// A rule that may notify now.
const AWAKE: &str = "c.enabled=true AND (r.snoozed_until IS NULL OR r.snoozed_until<=?1)";

/// The rules of one project that wait for `kinds`.
pub fn waiting_for(db: &Connection, project: &str, kinds: &[Kind]) -> Result<Vec<Rule>> {
    select(db, project, kinds, AWAKE)
}

/// The rules to tell that a monitor recovered. A page is resolved even if its rule is snoozed or
/// its channel switched off meanwhile.
pub fn told_of_recovery(db: &Connection, project: &str) -> Result<Vec<Rule>> {
    let condition = format!("(({AWAKE}) OR c.channel_type='escalation')");
    select(db, project, &[Kind::CheckDown], &condition)
}

fn select(db: &Connection, project: &str, kinds: &[Kind], condition: &str) -> Result<Vec<Rule>> {
    let kinds: Vec<_> = kinds.iter().map(|kind| format!("'{kind}'")).collect();
    let sql = format!(
        "{RULES} WHERE r.enabled=true AND {condition} AND r.project_id=?2
        AND r.rule_type IN ({}) ORDER BY r.id",
        kinds.join(",")
    );
    db.prepare(&sql)?
        .query_map(params![time_column(&now()), project], read)?
        .filter_map(Result::transpose)
        .collect()
}

/// Every rule that may notify now.
pub fn awake(db: &Connection) -> Result<Vec<Rule>> {
    let sql = format!("{RULES} WHERE r.enabled=true AND {AWAKE} ORDER BY r.id");
    db.prepare(&sql)?
        .query_map([time_column(&now())], read)?
        .filter_map(Result::transpose)
        .collect()
}

/// `None` for a kind that only a later version knows.
fn read(row: &Row) -> Result<Option<Rule>> {
    let Some(kind) = Kind::parse(&row.get::<_, String>(2)?) else {
        return Ok(None);
    };
    Ok(Some(Rule {
        id: row.get(0)?,
        project: row.get(1)?,
        kind,
        name: row.get(3)?,
        severity: Severity::parse(&row.get::<_, String>(4)?),
        cooldown_minutes: row.get(5)?,
        config: row.get(6)?,
        revision: row.get(7)?,
        channel: Channel {
            kind: row.get(8)?,
            config: row.get(9)?,
            name: row.get(10)?,
        },
        project_name: row.get(11)?,
    }))
}

/// Whether the rule and its channel are still what they were when the rule was read, and holds them
/// until the transaction ends.
pub fn unchanged(tx: &Connection, rule: &Rule) -> Result<bool> {
    let channel = tx
        .query_row(
            &format!(
                "SELECT c.channel_type,CAST(c.config AS TEXT),c.name FROM notification_rules r
                JOIN notification_channels c ON c.id=r.channel_id AND c.project_id=r.project_id
                WHERE r.id=? AND r.updated_at=? AND r.enabled=true AND c.enabled=true
                AND (r.snoozed_until IS NULL OR r.snoozed_until<=?){EDIT_LOCK_OF_R}"
            ),
            params![rule.id, rule.revision, time_column(&now())],
            |row| {
                Ok(Channel {
                    kind: row.get(0)?,
                    config: row.get(1)?,
                    name: row.get(2)?,
                })
            },
        )
        .optional()?;
    Ok(channel.is_some_and(|channel| channel == rule.channel))
}

/// The id of every rule and how many minutes it rests after it fired.
pub fn cooldowns(db: &Connection) -> Result<Vec<(i64, i64)>> {
    db.prepare("SELECT id,cooldown_minutes FROM notification_rules")?
        .query_map([], |r| Ok((r.get(0)?, r.get(1)?)))?
        .collect()
}

/// The rules that alert about the monitors of a project.
pub fn about_checks(db: &Connection, project: &str) -> Result<Vec<i64>> {
    db.prepare("SELECT id FROM notification_rules WHERE project_id=? AND rule_type='check_down'")?
        .query_map([project], |row| row.get(0))?
        .collect()
}
