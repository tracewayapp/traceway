//! The sessions of a project, by when they started or how long they lasted.

use std::{collections::HashMap, sync::Arc};

use axum::{Json, extract::State};
use rusqlite::{OptionalExtension, params};
use serde::Deserialize;
use serde_json::Value;

use super::{Activity, IDLE, MAX, Reason, Shown, TABLE, Time, days_around, placeholders};
use crate::{
    app::App,
    controllers::filters::suggestions,
    db::telemetry,
    error::{Result, validation},
    json::or_default,
    middleware::extract::Body,
    models::{
        attribute_filter::AttributeFilter,
        filter::{Listing, Suggest, Suggestions},
        page::{Page, Paginated},
        project::Project,
    },
    monitoring,
    repositories::telemetry::{attributes, suggestions::Source},
    time::stamp,
};

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Search {
    #[serde(default)]
    from_date: Time,
    to_date: Time,
    pagination: Page,
    #[serde(default)]
    order_by: String,
    #[serde(default)]
    sort_direction: String,
    #[serde(default)]
    search: String,
    #[serde(default, deserialize_with = "or_default")]
    attribute_filters: Vec<AttributeFilter>,
    /// Only sessions this trigger recorded.
    #[serde(default)]
    trigger_id: String,
    /// Only sessions a trigger of this SDK config rule recorded.
    #[serde(default)]
    rule_id: i64,
    suggest: Option<Suggest>,
}

pub(super) fn read(
    State(app): State<Arc<App>>,
    project: Project,
    Body(search): Body<Search>,
) -> Result<Json<Listing<Paginated<Shown>>>> {
    let page = search.pagination.check()?;
    if search.trigger_id.len() > 64 {
        return Err(validation("Invalid trigger ID"));
    }
    let mut triggers = Vec::new();
    if !search.trigger_id.is_empty() {
        triggers.push(vec![search.trigger_id.clone()]);
    }
    if search.rule_id != 0 {
        let of_rule = triggers_of(&app, &project, search.rule_id)?;
        if of_rule.is_empty() {
            return Ok(Json(match search.suggest {
                Some(_) => Listing::Suggestions(Suggestions::default()),
                None => Listing::Rows(Paginated {
                    data: Vec::new(),
                    pagination: page.of(0),
                }),
            }));
        }
        triggers.push(of_rule);
    }

    let mut query = search.query(&project.id, &triggers);
    if let Some(suggest) = &search.suggest {
        let source = Source {
            from: query.sql,
            args: query.args,
            fields: &[],
            attributes: &[("sessions.attributes", "")],
        };
        let suggestions = suggestions(&app, suggest, (search.from_date, search.to_date), source)?;
        return Ok(Json(Listing::Suggestions(suggestions)));
    }
    let db = app.view(None)?;
    let _loading = monitoring::span("loading sessions");
    let count = db
        .prepare(&format!("SELECT count(*) {}", query.sql))?
        .query_row(telemetry::params_from_iter(&query.args), |row| row.get(0))?;
    if search.order_by == "duration" {
        query = search.by_duration(query, &project.id)?;
    } else {
        query.sql = format!("SELECT * {} ORDER BY started_at", query.sql);
    }
    let sql = format!(
        "{} {} LIMIT {} OFFSET {}{}",
        query.sql,
        if search.sort_direction == "asc" {
            "ASC"
        } else {
            "DESC"
        },
        page.size(),
        page.offset(),
        if cfg!(feature = "pgch") {
            " SETTINGS join_use_nulls=1"
        } else {
            ""
        },
    );
    let mut sessions = telemetry::collect(&db, &sql, &query.args, Shown::read)?;
    search.settle(&db, &project.id, &mut sessions)?;
    attach_reasons(&db, &project.id, &mut sessions)?;
    Ok(Json(Listing::Rows(Paginated {
        data: sessions,
        pagination: page.of(count),
    })))
}

/// The triggers of an SDK config rule that can have recorded a session.
fn triggers_of(app: &App, project: &Project, rule: i64) -> Result<Vec<String>> {
    let settings: Value = app
        .read()?
        .query_row(
            "SELECT settings FROM sdk_config_rules WHERE project_id=? AND id=?",
            params![project.id, rule],
            |row| row.get(0),
        )
        .optional()?
        .ok_or_else(|| validation("The rule to filter by no longer exists"))?;
    let triggers = settings["triggers"].as_array().into_iter().flatten();
    Ok(triggers
        .filter_map(|trigger| trigger["id"].as_str())
        .filter(|id| !id.is_empty())
        .map(str::to_owned)
        .collect())
}

struct Statement {
    sql: String,
    args: Vec<String>,
}

impl Search {
    /// The sessions that match, as the part of a statement from its `FROM` on.
    fn query(&self, project: &str, triggers: &[Vec<String>]) -> Statement {
        let mut sql = format!("FROM {TABLE} WHERE project_id=? AND started_at BETWEEN ? AND ?");
        let mut args = vec![project.into(), stamp(self.from_date), stamp(self.to_date)];
        let search = self.search.trim();
        if !search.is_empty() {
            let (id, ip) = if cfg!(feature = "pgch") {
                (
                    "positionCaseInsensitiveUTF8(toString(id),?)>0",
                    "positionCaseInsensitiveUTF8(client_ip,?)>0",
                )
            } else {
                (
                    "instr(lower(sessions.id),lower(?))>0",
                    "instr(lower(client_ip),lower(?))>0",
                )
            };
            let attributes = attributes::any_value("sessions.attributes");
            sql += &format!(" AND ({id} OR {ip} OR {attributes})");
            args.extend(std::iter::repeat_n(search.to_owned(), 3));
        }
        for filter in self.attribute_filters.iter().filter(|f| !f.key.is_empty()) {
            let (test, values) = attributes::test(filter, "sessions.attributes");
            sql += &format!(" AND {test}");
            args.extend(values);
        }
        for any_of in triggers {
            sql += &format!(
                " AND id IN (SELECT session_id FROM session_recording_reasons
                WHERE project_id=? AND trigger_id IN ({}))",
                placeholders(any_of.len())
            );
            args.push(project.into());
            args.extend_from_slice(any_of);
        }
        Statement { sql, args }
    }

    /// `query` in the order of the length `Shown::settle` arrives at.
    fn by_duration(&self, mut query: Statement, project: &str) -> Result<Statement> {
        let (recorded, length) = settled_length();
        query.sql = format!(
            "SELECT s.* FROM (SELECT * {}) AS s {recorded} ORDER BY {length}",
            query.sql
        );
        query.args.extend([
            project.into(),
            stamp(self.from_date),
            stamp(self.to_date),
            project.into(),
        ]);
        query
            .args
            .extend(days_around(self.from_date, self.to_date)?);
        Ok(query)
    }

    fn settle(
        &self,
        db: &telemetry::Connection,
        project: &str,
        sessions: &mut [Shown],
    ) -> Result<()> {
        if sessions.is_empty() {
            return Ok(());
        }
        let sql = format!(
            "SELECT session_id,recorded_at,ended_at FROM session_recordings
            WHERE project_id=? AND recorded_at BETWEEN ? AND ? AND session_id IN ({})",
            placeholders(sessions.len())
        );
        let [from, to] = days_around(self.from_date, self.to_date)?;
        let ids = sessions.iter().map(|session| session.id.as_str());
        let args = [project, &from, &to].into_iter().chain(ids);
        let mut recorded = HashMap::<String, Vec<Activity>>::new();
        for (id, activity) in telemetry::collect(db, &sql, args, |row| {
            Ok((row.get("session_id")?, Activity::read(row)?))
        })? {
            recorded.entry(id).or_default().push(activity);
        }
        for session in sessions {
            session.settle(&recorded.remove(&session.id).unwrap_or_default());
        }
        Ok(())
    }
}

pub(super) fn attach_reasons(
    db: &telemetry::Connection,
    project: &str,
    sessions: &mut [Shown],
) -> Result<()> {
    if sessions.is_empty() {
        return Ok(());
    }
    let sql = format!(
        "SELECT trigger_id,MIN(name),MIN(sequence),revision,MIN(fired_at),session_id
        FROM session_recording_reasons WHERE project_id=? AND session_id IN ({})
        GROUP BY session_id,trigger_id,revision ORDER BY MIN(fired_at)",
        placeholders(sessions.len())
    );
    let ids = sessions.iter().map(|session| session.id.as_str());
    let mut reasons = HashMap::<String, Vec<Reason>>::new();
    for (id, reason) in telemetry::collect(db, &sql, std::iter::once(project).chain(ids), |row| {
        Ok((row.get(5)?, Reason::read(row)?))
    })? {
        reasons.entry(id).or_default().push(reason);
    }
    for session in sessions {
        session.recording_reasons = reasons.remove(&session.id).unwrap_or_default();
    }
    Ok(())
}

/// What to join the sessions `s` with, and the milliseconds `Shown::settle` arrives at for each.
fn settled_length() -> (String, String) {
    let (max, idle) = (MAX.num_minutes(), IDLE.num_minutes());
    let cap = MAX.num_milliseconds();
    let (at, inside, length);
    if cfg!(feature = "pgch") {
        at = "coalesce(r.ended_at,toDateTime64(r.recorded_at,3))";
        inside =
            format!("maxIfOrNull({at},{at}<=toDateTime64(o.started_at,3)+INTERVAL {max} MINUTE)");
        let last = format!(
            "greatest(if(assumeNotNull(a.last_activity)>toDateTime64(s.started_at,3)+INTERVAL {max} MINUTE,
             assumeNotNull(coalesce(a.span_activity,toDateTime64(s.started_at,3))),assumeNotNull(a.last_activity)),toDateTime64(s.started_at,3))"
        );
        length = format!(
            "if(a.last_activity IS NULL,least(intDiv(s.duration,1000000),{cap}),
             least(toInt64(dateDiff('millisecond',toDateTime64(s.started_at,3),if(s.ended_at>{last} AND s.ended_at<{last}+INTERVAL {idle} MINUTE,
             toDateTime64(assumeNotNull(s.ended_at),3),{last}))),{cap}))"
        );
    } else if cfg!(feature = "duckdb") {
        at = "coalesce(r.ended_at,r.recorded_at)";
        inside = format!("max(CASE WHEN {at}<=o.started_at+INTERVAL {max} MINUTE THEN {at} END)");
        let last = format!(
            "greatest(CASE WHEN a.last_activity>s.started_at+INTERVAL {max} MINUTE THEN coalesce(a.span_activity,s.started_at)
             ELSE a.last_activity END,s.started_at)"
        );
        length = format!(
            "CASE WHEN a.last_activity IS NULL THEN least(CAST(s.duration//1000000 AS BIGINT),{cap})
             ELSE least(epoch_ms(CASE WHEN s.ended_at>{last} AND s.ended_at<{last}+INTERVAL {idle} MINUTE
             THEN s.ended_at ELSE {last} END)-epoch_ms(s.started_at),{cap}) END"
        );
    } else {
        at = "coalesce(r.ended_at,r.recorded_at)";
        inside = format!(
            "max(CASE WHEN julianday({at})<=julianday(o.started_at)+{max}/1440.0 THEN {at} END)"
        );
        let last = format!(
            "max(CASE WHEN julianday(a.last_activity)>julianday(s.started_at)+{max}/1440.0 THEN coalesce(a.span_activity,s.started_at)
             ELSE a.last_activity END,s.started_at)"
        );
        length = format!(
            "CASE WHEN a.last_activity IS NULL THEN min(s.duration/1000000,{cap})
             ELSE min(CAST(round((julianday(CASE WHEN s.ended_at>{last} AND julianday(s.ended_at)<julianday({last})+{idle}/1440.0
             THEN s.ended_at ELSE {last} END)-julianday(s.started_at))*86400000) AS INTEGER),{cap}) END"
        );
    }
    let recorded = format!(
        "LEFT JOIN (SELECT r.session_id AS sid,max({at}) AS last_activity,{inside} AS span_activity FROM session_recordings r
         JOIN (SELECT id,started_at FROM {TABLE} WHERE project_id=? AND started_at BETWEEN ? AND ?) AS o ON o.id=r.session_id
         WHERE r.project_id=? AND r.recorded_at BETWEEN ? AND ? GROUP BY r.session_id) AS a ON a.sid=s.id"
    );
    (recorded, length)
}
