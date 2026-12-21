use super::*;
use gobind::Go;
use plan::field;
use telemetry::params_from_iter;

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Filter {
    key: String,
    value: String,
    exclude: bool,
    contains: bool,
}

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
    (
        "attributeFilters",
        Go::Rows(
            "SessionAttributeFilter",
            &[
                ("key", Go::Text),
                ("value", Go::Text),
                ("exclude", Go::Flag),
                ("contains", Go::Flag),
            ],
        ),
    ),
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
    let value = if cfg!(feature = "duckdb") {
        "json_extract_string(attr.value,'$')"
    } else {
        "attr.value"
    };
    if !search.is_empty() {
        if cfg!(feature = "pgch") {
            clause.push_str(" AND (positionCaseInsensitiveUTF8(toString(id),?)>0 OR positionCaseInsensitiveUTF8(client_ip,?)>0 OR arrayExists(v -> positionCaseInsensitiveUTF8(v,?)>0,mapValues(attributes)))")
        } else {
            clause.push_str(&format!(" AND (instr(lower(sessions.id),lower(?))>0 OR instr(lower(client_ip),lower(?))>0 OR EXISTS (SELECT 1 FROM json_each(sessions.attributes) AS attr WHERE instr(lower({value}),lower(?))>0))"))
        }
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
        clause.push_str(if f.exclude { " AND NOT " } else { " AND " });
        args.push(f.key.clone());
        if cfg!(feature = "pgch") {
            clause.push_str("(mapContains(attributes,?) AND ");
            clause.push_str(if f.contains {
                "positionCaseInsensitiveUTF8(attributes[?],?)>0)"
            } else {
                "attributes[?]=?)"
            });
            args.push(f.key.clone());
        } else {
            clause.push_str("EXISTS (SELECT 1 FROM json_each(sessions.attributes) AS attr WHERE attr.key=? AND ");
            if f.contains {
                clause.push_str(&format!("instr(lower({value}),lower(?))>0)"))
            } else {
                clause.push_str(&format!("{value}=?)"))
            }
        }
        args.push(f.value.clone());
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
    let db = app.store()?;
    let _loading = monitoring::span("loading sessions");
    let _failing = monitoring::error_context("error loading sessions");
    let mut args = vec![p.to_string(), stamp(from), stamp(to)];
    let sql = format!(
        "FROM {table} WHERE project_id=? AND started_at BETWEEN ? AND ?{}",
        filter(&q, p, &mut args)
    );
    let duration = q.base.order_by == "duration";
    let mut data = Vec::new();
    let limit = q.base.pagination.page_size;
    let order = if q.base.sort_direction == "asc" {
        "ASC"
    } else {
        "DESC"
    };
    let suffix = if duration {
        String::new()
    } else {
        format!(" LIMIT {limit} OFFSET {offset}")
    };
    let mut stmt = db.prepare(&format!(
        "SELECT * {sql} ORDER BY started_at {order}{suffix}"
    ))?;
    let mut rows = stmt.query(params_from_iter(&args))?;
    while let Some(r) = rows.next()? {
        data.push(session_row(r)?)
    }
    for chunk in data.chunks_mut(200) {
        activity(&db, p, chunk, from, to)?
    }
    let total = if duration {
        let total = data.len();
        data.sort_by_key(|s| s["duration"].as_i64().unwrap_or_default());
        if order == "DESC" {
            data.reverse()
        }
        data = data.into_iter().skip(offset).take(limit).collect();
        total
    } else {
        db.query_row(
            &format!("SELECT count(*) {sql}"),
            params_from_iter(args),
            |r| r.get(0),
        )?
    };
    attach_reasons(&db, p, &mut data)?;
    Ok(json!({"data":go_list(data),"pagination":q.base.pagination.response(total)}))
}
