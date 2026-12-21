use super::*;
use details::Filter;
use gobind::Go;
use plan::field;
use telemetry::params_from_iter;

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct List {
    trigger_id: String,
    rule_id: i64,
    search: String,
    attribute_filters: Vec<Filter>,
    #[serde(flatten)]
    base: details::Search,
}

const SEARCH: gobind::Fields = &[
    ("triggerId", Go::Text),
    ("ruleId", Go::Int),
    ("fromDate", Go::Time),
    ("toDate", Go::Time),
    ("orderBy", Go::Text),
    ("sortDirection", Go::Text),
    ("search", Go::Text),
    ("attributeFilters", details::FILTERS),
    ("pagination", gobind::PAGE),
];

fn trigger_ids(app: &App, p: &str, id: i64) -> Result<Vec<String>> {
    let settings = app
        .read()?
        .query_row(
            "SELECT settings FROM sdk_config_rules WHERE project_id=? AND id=?",
            params![p, id],
            |row| row.get::<_, crate::go_json::Column>(0).map(|c| c.0),
        )
        .optional()?
        .ok_or(validation("The rule to filter by no longer exists"))?;
    Ok(settings["triggers"]
        .as_array()
        .into_iter()
        .flatten()
        .map(|t| field(t, "id"))
        .filter(|id| !id.is_empty() && !id.contains(','))
        .map(String::from)
        .collect())
}

fn marks(n: usize) -> String {
    vec!["?"; n].join(",")
}

fn filter(q: &List, p: &str, args: &mut Vec<String>) -> String {
    let search = q.search.trim();
    let mut clause = String::new();
    if !search.is_empty() {
        let values = details::any_value("sessions.attributes");
        clause = if cfg!(feature = "pgch") {
            format!(
                " AND (positionCaseInsensitiveUTF8(toString(id),?)>0 OR positionCaseInsensitiveUTF8(client_ip,?)>0 OR {values})"
            )
        } else {
            format!(
                " AND (instr(lower(sessions.id),lower(?))>0 OR instr(lower(client_ip),lower(?))>0 OR {values})"
            )
        };
        args.extend(vec![search.to_string(); 3])
    }
    for f in &q.attribute_filters {
        if f.key.is_empty() {
            continue;
        }
        if f.key == "__recording_trigger" {
            let triggers = f.value.split(',').collect::<Vec<_>>();
            clause.push_str(&format!(" AND id IN (SELECT session_id FROM session_recording_reasons WHERE project_id=? AND trigger_id IN ({}))",marks(triggers.len())));
            args.push(p.to_string());
            args.extend(triggers.into_iter().map(String::from));
            continue;
        }
        let (test, values) = f.test("sessions.attributes");
        clause.push_str(&format!(" AND {test}"));
        args.extend(values);
    }
    clause
}

fn activity(
    db: &telemetry::Connection,
    p: &str,
    items: &mut [Value],
    from: Time,
    to: Time,
) -> Result<()> {
    if items.is_empty() {
        return Ok(());
    }
    let lower = stamp(from - Delta::days(1));
    let upper = stamp(to + Delta::days(1));
    let args = [p, &lower, &upper]
        .into_iter()
        .chain(items.iter().map(|v| field(v, "id")));
    let mut stmt=db.prepare(&format!("SELECT session_id,recorded_at,ended_at FROM session_recordings WHERE project_id=? AND recorded_at BETWEEN ? AND ? AND session_id IN ({})",marks(items.len())))?;
    let mut rows = stmt.query(params_from_iter(args))?;
    let mut groups = HashMap::<String, Vec<Segment>>::new();
    while let Some(r) = rows.next()? {
        let received = date(&display_date(r.get(1)?))?;
        let activity = r
            .get::<_, Option<String>>(2)?
            .map(display_date)
            .and_then(|s| date(&s).ok())
            .unwrap_or(received);
        groups.entry(r.get(0)?).or_default().push(Segment {
            path: String::new(),
            activity,
            received,
        })
    }
    for item in items {
        let segments = groups
            .get(field(item, "id"))
            .map(Vec::as_slice)
            .unwrap_or_default();
        resolve(item, segments)?;
    }
    Ok(())
}

pub(super) fn attach_reasons(
    db: &telemetry::Connection,
    p: &str,
    items: &mut [Value],
) -> Result<()> {
    if items.is_empty() {
        return Ok(());
    }
    let mut stmt=db.prepare(&format!("SELECT trigger_id,MIN(name),MIN(sequence),revision,MIN(fired_at),session_id FROM session_recording_reasons WHERE project_id=? AND session_id IN ({}) GROUP BY session_id,trigger_id,revision ORDER BY MIN(fired_at)",marks(items.len())))?;
    let args = std::iter::once(p).chain(items.iter().map(|s| field(s, "id")));
    let mut rows = stmt.query(params_from_iter(args))?;
    let mut groups = HashMap::<String, Vec<Value>>::new();
    while let Some(r) = rows.next()? {
        groups.entry(r.get(5)?).or_default().push(reason(r)?);
    }
    for item in items {
        if let Some(reasons) = groups.get(field(item, "id")) {
            item["recordingReasons"] = json!(reasons)
        }
        crate::go_json::order(
            item,
            &[
                "recordingReasons",
                "id",
                "projectId",
                "startedAt",
                "endedAt",
                "duration",
                "clientIP",
                "attributes",
                "appVersion",
                "serverName",
                "traceId",
                "hasRecording",
            ],
        );
    }
    Ok(())
}

/// The recordings to join the sessions `s` with, and the milliseconds `resolve` arrives at for each, to
/// sort by (Go's sessionDurationSortKey).
fn by_duration(table: &str) -> (String, String) {
    let (max, idle) = (MAX.num_minutes(), IDLE.num_minutes());
    let cap = MAX.num_milliseconds();
    let (at, span, last, key);
    if cfg!(feature = "pgch") {
        at = "coalesce(r.ended_at,toDateTime64(r.recorded_at,3))";
        span =
            format!("maxIfOrNull({at},{at}<=toDateTime64(o.started_at,3)+INTERVAL {max} MINUTE)");
        last = format!(
            "greatest(if(assumeNotNull(a.last_activity)>toDateTime64(s.started_at,3)+INTERVAL {max} MINUTE,
             assumeNotNull(coalesce(a.span_activity,toDateTime64(s.started_at,3))),assumeNotNull(a.last_activity)),toDateTime64(s.started_at,3))"
        );
        key = format!(
            "if(a.last_activity IS NULL,least(intDiv(s.duration,1000000),{cap}),
             least(toInt64(dateDiff('millisecond',toDateTime64(s.started_at,3),if(s.ended_at>{last} AND s.ended_at<{last}+INTERVAL {idle} MINUTE,
             toDateTime64(assumeNotNull(s.ended_at),3),{last}))),{cap}))"
        );
    } else if cfg!(feature = "duckdb") {
        at = "coalesce(r.ended_at,r.recorded_at)";
        span = format!("max(CASE WHEN {at}<=o.started_at+INTERVAL {max} MINUTE THEN {at} END)");
        last = format!(
            "greatest(CASE WHEN a.last_activity>s.started_at+INTERVAL {max} MINUTE THEN coalesce(a.span_activity,s.started_at)
             ELSE a.last_activity END,s.started_at)"
        );
        key = format!(
            "CASE WHEN a.last_activity IS NULL THEN least(CAST(s.duration//1000000 AS BIGINT),{cap})
             ELSE least(epoch_ms(CASE WHEN s.ended_at>{last} AND s.ended_at<{last}+INTERVAL {idle} MINUTE
             THEN s.ended_at ELSE {last} END)-epoch_ms(s.started_at),{cap}) END"
        );
    } else {
        at = "coalesce(r.ended_at,r.recorded_at)";
        span = format!(
            "max(CASE WHEN julianday({at})<=julianday(o.started_at)+{max}/1440.0 THEN {at} END)"
        );
        last = format!(
            "max(CASE WHEN julianday(a.last_activity)>julianday(s.started_at)+{max}/1440.0 THEN coalesce(a.span_activity,s.started_at)
             ELSE a.last_activity END,s.started_at)"
        );
        key = format!(
            "CASE WHEN a.last_activity IS NULL THEN min(s.duration/1000000,{cap})
             ELSE min(CAST(round((julianday(CASE WHEN s.ended_at>{last} AND julianday(s.ended_at)<julianday({last})+{idle}/1440.0
             THEN s.ended_at ELSE {last} END)-julianday(s.started_at))*86400000) AS INTEGER),{cap}) END"
        );
    }
    let join = format!(
        "LEFT JOIN (SELECT r.session_id AS sid,max({at}) AS last_activity,{span} AS span_activity FROM session_recordings r
         JOIN (SELECT id,started_at FROM {table} WHERE project_id=? AND started_at BETWEEN ? AND ?) AS o ON o.id=r.session_id
         WHERE r.project_id=? AND r.recorded_at BETWEEN ? AND ? GROUP BY r.session_id) AS a ON a.sid=s.id"
    );
    (join, key)
}

pub fn read(app: &App, c: &Call, p: &str, table: &str) -> Result {
    let mut q: List = gobind::read(&c.body, "SessionSearchRequest", SEARCH)?;
    let offset = q.base.pagination.offset()?;
    let (from, to) = q.base.times()?;
    if q.trigger_id.len() > 64 {
        return Err(validation("Invalid trigger ID"));
    }
    if !q.trigger_id.is_empty() {
        q.attribute_filters.push(Filter {
            key: "__recording_trigger".into(),
            value: std::mem::take(&mut q.trigger_id),
            ..Default::default()
        });
    }
    if q.rule_id != 0 {
        let ids = trigger_ids(app, p, q.rule_id)?;
        if ids.is_empty() {
            return Ok(json!({"data":[],"pagination":q.base.pagination.response(0)}));
        }
        q.attribute_filters.push(Filter {
            key: "__recording_trigger".into(),
            value: ids.join(","),
            ..Default::default()
        });
    }
    let db = app.view(None)?;
    let _loading = monitoring::span("loading sessions");
    let _failing = monitoring::error_context("error loading sessions");
    let mut args = vec![p.to_string(), stamp(from), stamp(to)];
    let sql = format!(
        "FROM {table} WHERE project_id=? AND started_at BETWEEN ? AND ?{}",
        filter(&q, p, &mut args)
    );
    let limit = q.base.pagination.page_size;
    let direction = if q.base.sort_direction == "asc" {
        "ASC"
    } else {
        "DESC"
    };
    let count = db.query_row(
        &format!("SELECT count(*) {sql}"),
        params_from_iter(&args),
        |r| r.get(0),
    )?;
    let order = if q.base.order_by == "duration" {
        let (join, key) = by_duration(table);
        let days = [stamp(from - Delta::days(1)), stamp(to + Delta::days(1))];
        args.extend([p.to_string(), stamp(from), stamp(to), p.to_string()]);
        args.extend(days);
        format!("SELECT s.* FROM (SELECT * {sql}) AS s {join} ORDER BY {key}")
    } else {
        format!("SELECT * {sql} ORDER BY started_at")
    };
    let nulls = if cfg!(feature = "pgch") {
        " SETTINGS join_use_nulls=1"
    } else {
        ""
    };
    let mut data = db
        .prepare(&format!(
            "{order} {direction} LIMIT {limit} OFFSET {offset}{nulls}"
        ))?
        .query_map(params_from_iter(&args), session_row)?
        .collect::<telemetry::Result<Vec<_>>>()?;
    activity(&db, p, &mut data, from, to)?;
    attach_reasons(&db, p, &mut data)?;
    Ok(json!({"data":go_list(data),"pagination":q.base.pagination.response(count)}))
}
