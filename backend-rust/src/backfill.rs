//! Data migrations Go runs after the schema migrations (backfill.Run* and sourcemapbackfill).
use super::*;
use serde::Serialize;
use std::collections::{HashMap, HashSet};

const MAX_NAME: usize = 100;
const OTEL_AGENT: &str = "traceway-otel-agent";
const WEB_PERFORMANCE: &str = "browser-performance";
const FILESYSTEM_METRIC: &str = "system.filesystem.utilization";
const BROKEN_FILESYSTEM_SOURCES: &str = r#"[{"type":"metric","name":"system.filesystem.utilization","aggregation":"max","tagFilters":{"state":"used"},"groupBy":"server_name","label":"Used"}]"#;

#[derive(Clone, Debug, Default, Deserialize, Serialize, PartialEq)]
struct Widget {
    #[serde(default)]
    id: String,
    #[serde(default)]
    title: String,
    #[serde(default, rename = "widgetType")]
    widget_type: String,
    #[serde(default)]
    config: Value,
}
#[derive(Debug, Default, Deserialize, Serialize)]
struct Definition {
    #[serde(default, rename = "schemaVersion")]
    schema_version: i64,
    #[serde(default)]
    widgets: Vec<Widget>,
}

fn parse_definition(raw: &str) -> anyhow::Result<Definition> {
    let mut def: Definition = if raw.is_empty() {
        Definition::default()
    } else {
        serde_json::from_str(raw)?
    };
    anyhow::ensure!(
        (0..=1).contains(&def.schema_version),
        "unsupported dashboard schemaVersion {}",
        def.schema_version
    );
    def.schema_version = 1;
    Ok(def)
}
fn marshal(def: &mut Definition) -> String {
    def.schema_version = 1;
    serde_json::to_string(def).unwrap_or_default()
}
fn widget_id() -> String {
    format!("w_{}", &Uuid::new_v4().simple().to_string()[..8])
}
fn ensure_widget_ids(def: &mut Definition) {
    let mut seen = HashSet::new();
    for w in &mut def.widgets {
        if w.id.is_empty()
            || w.id == "reorder"
            || w.id.len() > 20
            || !w
                .id
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-'))
            || seen.contains(&w.id)
        {
            w.id = widget_id();
            while seen.contains(&w.id) {
                w.id = widget_id();
            }
        }
        seen.insert(w.id.clone());
    }
}
fn truncate(s: &str, n: usize) -> String {
    s.chars().take(n).collect()
}
fn canonical(v: &Value) -> String {
    v.to_string()
}

fn marked(tx: &Connection, name: &str) -> rusqlite::Result<bool> {
    tx.prepare("SELECT 1 FROM backfill_runs WHERE name=?")?
        .exists([name])
}
fn mark(tx: &Connection, name: &str) -> rusqlite::Result<()> {
    tx.execute(
        "INSERT INTO backfill_runs(name,ran_at) VALUES(?,?)",
        params![name, now()],
    )?;
    Ok(())
}
#[cfg(feature = "pgch")]
fn lock(tx: &Connection, key: i64) -> rusqlite::Result<()> {
    tx.query_row(&format!("SELECT pg_advisory_xact_lock({key})"), [], |_| {
        Ok(())
    })
}
#[cfg(not(feature = "pgch"))]
fn lock(_: &Connection, _: i64) -> rusqlite::Result<()> {
    Ok(())
}

pub fn run(app: &Arc<App>) -> anyhow::Result<()> {
    let mut db = app
        .main
        .lock()
        .map_err(|_| anyhow::anyhow!("database unavailable"))?;
    widget_groups(&mut db).map_err(|e| anyhow::anyhow!("dashboards backfill failed: {e}"))?;
    for (name, upgrade) in [
        (
            "otel-agent-dashboard-sources-v2",
            upgrade_otel_agent as Upgrade,
        ),
        (
            "otel-agent-filesystem-utilization-v1",
            fix_filesystem_source as Upgrade,
        ),
    ] {
        otel_agent(&mut db, name, upgrade)
            .map_err(|e| anyhow::anyhow!("OTel agent dashboard backfill failed: {e}"))?;
    }
    browser_defaults(&mut db)
        .map_err(|e| anyhow::anyhow!("browser defaults migration failed: {e}"))?;
    web_performance(&mut db)
        .map_err(|e| anyhow::anyhow!("Web Performance dashboard backfill failed: {e}"))?;
    drop(db);
    let app = app.clone();
    std::thread::spawn(move || {
        if let Err(e) = source_maps(&app) {
            monitoring::capture(format!("source map flatten: {e}"));
        }
    });
    Ok(())
}

fn widget_groups(db: &mut Connection) -> anyhow::Result<()> {
    let tx = db.transaction()?;
    lock(&tx, 824737001)?;
    if marked(&tx, "dashboards")? {
        return Ok(());
    }
    let mut converted = 0;
    if !tx.prepare("SELECT 1 FROM dashboards")?.exists([])? {
        converted = convert_widget_groups(&tx)?;
    }
    mark(&tx, "dashboards")?;
    tx.commit()?;
    if converted > 0 {
        monitoring::log(&format!(
            "dashboards backfill: converted {converted} widget group(s) into dashboards"
        ));
    }
    Ok(())
}

fn convert_widget_groups(tx: &Connection) -> anyhow::Result<usize> {
    struct Group {
        id: i64,
        project: String,
        name: String,
        description: String,
        created_by: Option<i64>,
        created_at: String,
        updated_at: String,
        org: i64,
        project_name: String,
    }
    let groups = tx
        .prepare(
            "SELECT wg.id, wg.project_id, wg.name, COALESCE(wg.description, ''), wg.created_by,
                CAST(wg.created_at AS TEXT), CAST(wg.updated_at AS TEXT), p.organization_id, p.name
            FROM widget_groups wg JOIN projects p ON p.id = wg.project_id
            WHERE p.organization_id IS NOT NULL
            ORDER BY wg.project_id ASC, wg.is_default DESC, wg.name ASC",
        )?
        .query_map([], |r| {
            Ok(Group {
                id: r.get(0)?,
                project: r.get(1)?,
                name: r.get(2)?,
                description: r.get(3)?,
                created_by: r.get(4)?,
                created_at: r.get(5)?,
                updated_at: r.get(6)?,
                org: r.get(7)?,
                project_name: r.get(8)?,
            })
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    let mut positions: HashMap<String, i64> = HashMap::new();
    let mut used: HashMap<i64, HashSet<String>> = HashMap::new();
    for g in &groups {
        let widgets = tx
            .prepare(
                "SELECT id, title, widget_type, CAST(config AS TEXT) FROM widget_group_widgets
                WHERE widget_group_id = ? ORDER BY position ASC",
            )?
            .query_map([g.id], |r| {
                Ok((
                    r.get::<_, i64>(0)?,
                    r.get::<_, String>(1)?,
                    r.get::<_, String>(2)?,
                    r.get::<_, Option<String>>(3)?.unwrap_or_default(),
                ))
            })?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        let mut def = Definition::default();
        let mut ids = HashMap::new();
        let mut taken_ids = HashSet::new();
        for (id, title, widget_type, config) in widgets {
            let mut uid = widget_id();
            while taken_ids.contains(&uid) {
                uid = widget_id();
            }
            taken_ids.insert(uid.clone());
            ids.insert(id, uid.clone());
            let config = if config.is_empty() {
                json!({})
            } else {
                serde_json::from_str(&config)?
            };
            def.widgets.push(Widget {
                id: uid,
                title,
                widget_type,
                config,
            });
        }
        let names = used.entry(g.org).or_default();
        let name = unique_group_name(names, &g.name, &g.project_name);
        names.insert(name.to_lowercase());
        let dashboard: i64 = tx.query_row(
            "INSERT INTO dashboards(organization_id,name,description,definition,template_key,created_by,created_at,updated_at)
             VALUES(?,?,?,?,NULL,?,?,?) RETURNING id",
            params![g.org, name, g.description, marshal(&mut def), g.created_by, g.created_at, g.updated_at],
            |r| r.get(0),
        )?;
        let position = positions.entry(g.project.clone()).or_default();
        tx.execute(
            "INSERT INTO project_dashboards(project_id,dashboard_id,position,created_at) VALUES(?,?,?,?)
             ON CONFLICT(project_id,dashboard_id) DO NOTHING",
            params![g.project, dashboard, *position, g.created_at],
        )?;
        *position += 1;
        let starred = tx
            .prepare(
                "SELECT sw.widget_id, sw.position, sw.col_span, sw.size, CAST(sw.created_at AS TEXT)
                FROM starred_widgets sw JOIN widget_group_widgets wgw ON wgw.id = sw.widget_id
                WHERE wgw.widget_group_id = ? ORDER BY sw.position ASC, sw.id ASC",
            )?
            .query_map([g.id], |r| {
                Ok((
                    r.get::<_, i64>(0)?,
                    r.get::<_, i64>(1)?,
                    r.get::<_, i64>(2)?,
                    r.get::<_, String>(3)?,
                    r.get::<_, String>(4)?,
                ))
            })?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        for (widget, position, span, size, created) in starred {
            let Some(uid) = ids.get(&widget) else {
                continue;
            };
            tx.execute(
                "INSERT INTO starred_dashboard_widgets(project_id,dashboard_id,widget_id,position,col_span,size,created_at)
                 VALUES(?,?,?,?,?,?,?) ON CONFLICT(project_id,dashboard_id,widget_id) DO NOTHING",
                params![g.project, dashboard, uid, position, span, size, created],
            )?;
        }
    }
    Ok(groups.len())
}

fn unique_group_name(used: &HashSet<String>, group: &str, project: &str) -> String {
    let base = truncate(group, MAX_NAME);
    if !used.contains(&base.to_lowercase()) {
        return base;
    }
    (1..)
        .map(|n| suffixed_name(&base, project, n))
        .find(|c| !used.contains(&c.to_lowercase()))
        .unwrap_or_default()
}
fn suffixed_name(base: &str, project: &str, n: usize) -> String {
    let numeral = if n > 1 {
        format!(" {n}")
    } else {
        String::new()
    };
    let max_project = MAX_NAME.saturating_sub(4 + numeral.chars().count());
    let suffix = format!(" ({}){numeral}", truncate(project, max_project));
    let limit = MAX_NAME.saturating_sub(suffix.chars().count()).max(1);
    truncate(base, limit) + &suffix
}

fn unique_name(taken: impl Fn(&str) -> bool, base: &str, project: &str) -> String {
    let mut name = truncate(base.trim(), MAX_NAME);
    if !taken(&name) {
        return name;
    }
    let project = project.trim();
    if !project.is_empty() {
        name = truncate(&format!("{name} · {project}"), MAX_NAME)
            .trim()
            .to_string();
        if !taken(&name) {
            return name;
        }
    }
    let stem = name;
    (2..)
        .map(|n| {
            let suffix = format!(" {n}");
            truncate(&stem, MAX_NAME - suffix.chars().count()) + &suffix
        })
        .find(|c| !taken(c))
        .unwrap_or_default()
}

type Upgrade = fn(&mut Definition, &HashMap<String, Value>) -> anyhow::Result<bool>;

fn template(tx: &Connection, key: &str) -> rusqlite::Result<Option<(String, String, String)>> {
    tx.query_row(
        "SELECT name, description, CAST(definition AS TEXT) FROM dashboard_templates WHERE key=?",
        [key],
        |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
    )
    .optional()
}
fn installed(tx: &Connection, key: &str) -> rusqlite::Result<Vec<(i64, String)>> {
    tx.prepare("SELECT id, CAST(definition AS TEXT) FROM dashboards WHERE template_key=?")?
        .query_map([key], |r| Ok((r.get(0)?, r.get(1)?)))?
        .collect()
}

fn otel_agent(db: &mut Connection, name: &str, upgrade: Upgrade) -> anyhow::Result<()> {
    let tx = db.transaction()?;
    lock(&tx, 824737006)?;
    if marked(&tx, name)? {
        return Ok(());
    }
    let mut updated = 0;
    if let Some((_, _, definition)) = template(&tx, OTEL_AGENT)? {
        let sources = sources_by_metric(&parse_definition(&definition)?)?;
        for (id, definition) in installed(&tx, OTEL_AGENT)? {
            let mut def = parse_definition(&definition)
                .map_err(|e| anyhow::anyhow!("dashboard {id}: {e}"))?;
            if !upgrade(&mut def, &sources).map_err(|e| anyhow::anyhow!("dashboard {id}: {e}"))? {
                continue;
            }
            tx.execute(
                "UPDATE dashboards SET definition=?, updated_at=? WHERE id=?",
                params![marshal(&mut def), now(), id],
            )?;
            updated += 1;
        }
    }
    mark(&tx, name)?;
    tx.commit()?;
    if updated > 0 {
        monitoring::log(&format!(
            "Backfill: updated the widget sources of {updated} OTel agent dashboard(s)"
        ));
    }
    Ok(())
}

fn config_object(config: &Value) -> anyhow::Result<Option<&serde_json::Map<String, Value>>> {
    match config {
        Value::Object(m) => Ok(Some(m)),
        Value::Null => Ok(None),
        _ => anyhow::bail!("widget config is not an object"),
    }
}

fn sources_by_metric(def: &Definition) -> anyhow::Result<HashMap<String, Value>> {
    let mut by_metric = HashMap::new();
    for w in &def.widgets {
        let Some(sources) = config_object(&w.config)?.and_then(|c| c.get("sources")) else {
            continue;
        };
        if let Some(name) = sources
            .as_array()
            .filter(|a| a.iter().all(Value::is_object))
            .and_then(|a| a.first())
            .and_then(|s| match s.get("name") {
                None | Some(Value::Null) => Some(""),
                Some(v) => v.as_str(),
            })
            .filter(|n| !n.is_empty())
        {
            by_metric.insert(name.to_string(), sources.clone());
        }
    }
    Ok(by_metric)
}

fn original_source(sources: &Value) -> Option<&str> {
    let [source] = sources.as_array()?.as_slice() else {
        return None;
    };
    let source = source.as_object()?;
    if source
        .keys()
        .any(|k| !matches!(k.as_str(), "type" | "name" | "aggregation"))
    {
        return None;
    }
    let name = source.get("name")?.as_str().filter(|n| !n.is_empty())?;
    match source.get("aggregation") {
        None | Some(Value::Null) => {}
        Some(Value::String(a)) if a.is_empty() || a == "avg" => {}
        _ => return None,
    }
    Some(name)
}

fn replace_sources(
    def: &mut Definition,
    mut pick: impl FnMut(&Value) -> Option<Value>,
) -> anyhow::Result<bool> {
    let mut changed = false;
    for w in &mut def.widgets {
        config_object(&w.config)?;
        let Some(sources) = w.config.get("sources") else {
            continue;
        };
        if let Some(replacement) = pick(sources) {
            w.config["sources"] = replacement;
            changed = true;
        }
    }
    Ok(changed)
}

fn upgrade_otel_agent(
    def: &mut Definition,
    template: &HashMap<String, Value>,
) -> anyhow::Result<bool> {
    replace_sources(def, |sources| {
        let replacement = template.get(original_source(sources)?)?;
        (replacement != sources).then(|| replacement.clone())
    })
}

fn fix_filesystem_source(
    def: &mut Definition,
    template: &HashMap<String, Value>,
) -> anyhow::Result<bool> {
    let broken = canonical(&serde_json::from_str(BROKEN_FILESYSTEM_SOURCES)?);
    let Some(replacement) = template.get(FILESYSTEM_METRIC) else {
        return Ok(false);
    };
    if canonical(replacement) == broken {
        return Ok(false);
    }
    replace_sources(def, |sources| {
        (canonical(sources) == broken).then(|| replacement.clone())
    })
}

fn browser_defaults(db: &mut Connection) -> anyhow::Result<()> {
    const NAME: &str = "browser-project-default-dashboards-v2.1";
    let tx = db.transaction()?;
    lock(&tx, 824737008)?;
    if marked(&tx, NAME)? {
        return Ok(());
    }
    let projects = tx
        .prepare(
            "SELECT id, organization_id, name, framework FROM projects
             WHERE organization_id IS NOT NULL ORDER BY organization_id, id",
        )?
        .query_map([], |r| {
            Ok((
                r.get::<_, String>(0)?,
                r.get::<_, i64>(1)?,
                r.get::<_, String>(2)?,
                r.get::<_, String>(3)?,
            ))
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    for (project, org, name, framework) in projects {
        if matches!(framework.as_str(), "react" | "svelte" | "vuejs" | "jquery") {
            ensure_default(&tx, &project, org, &name, WEB_PERFORMANCE)?;
        }
    }
    mark(&tx, NAME)?;
    tx.commit()?;
    Ok(())
}

fn ensure_default(
    tx: &Connection,
    project: &str,
    org: i64,
    project_name: &str,
    key: &str,
) -> anyhow::Result<()> {
    #[cfg(feature = "pgch")]
    tx.query_row(
        &format!("SELECT pg_advisory_xact_lock(824738, {org})"),
        [],
        |_| Ok(()),
    )?;
    if tx
        .prepare(
            "SELECT 1 FROM dashboards d JOIN project_dashboards pd ON pd.dashboard_id = d.id
             WHERE pd.project_id = ? AND d.template_key = ?",
        )?
        .exists(params![project, key])?
    {
        return Ok(());
    }
    let (base, description, definition) = template(tx, key)?
        .ok_or_else(|| anyhow::anyhow!("{key} dashboard template is not seeded"))?;
    let mut def = parse_definition(&definition)?;
    ensure_widget_ids(&mut def);
    let used = tx
        .prepare("SELECT name FROM dashboards WHERE organization_id = ?")?
        .query_map([org], |r| r.get::<_, String>(0))?
        .map(|n| n.map(|n| n.to_lowercase()))
        .collect::<rusqlite::Result<HashSet<_>>>()?;
    let name = unique_name(|n| used.contains(&n.to_lowercase()), &base, project_name);
    let at = now();
    let dashboard: i64 = tx.query_row(
        "INSERT INTO dashboards(organization_id,name,description,definition,template_key,created_by,created_at,updated_at)
         VALUES(?,?,?,?,?,NULL,?,?) RETURNING id",
        params![org, name, description, marshal(&mut def), key, at, at],
        |r| r.get(0),
    )?;
    tx.execute(
        "INSERT INTO project_dashboards(project_id,dashboard_id,position,created_at)
         VALUES(?,?,(SELECT COALESCE(MAX(position),-1)+1 FROM project_dashboards WHERE project_id=?),?)",
        params![project, dashboard, project, at],
    )?;
    Ok(())
}

// The widgets of the Web Performance template as first seeded, by title, with
// canonical configs. An installed widget equal to one of these was never edited.
const ORIGINAL_WEB_PERFORMANCE: &[(&str, &str, &str)] = &[
    (
        "Largest Contentful Paint (ms)",
        "line_chart",
        r#"{"sources":[{"aggregation":"avg","label":"Average","name":"browser.web_vital.lcp","type":"metric"},{"aggregation":"max","label":"Slowest","name":"browser.web_vital.lcp","type":"metric"}]}"#,
    ),
    (
        "Interaction to Next Paint (ms)",
        "line_chart",
        r#"{"sources":[{"aggregation":"avg","label":"Average","name":"browser.web_vital.inp","type":"metric"},{"aggregation":"max","label":"Slowest","name":"browser.web_vital.inp","type":"metric"}]}"#,
    ),
    (
        "Cumulative Layout Shift",
        "line_chart",
        r#"{"sources":[{"aggregation":"avg","label":"Average","name":"browser.web_vital.cls","type":"metric"},{"aggregation":"max","label":"Worst","name":"browser.web_vital.cls","type":"metric"}]}"#,
    ),
    (
        "First Contentful Paint (ms)",
        "line_chart",
        r#"{"sources":[{"aggregation":"avg","label":"Average","name":"browser.web_vital.fcp","type":"metric"}]}"#,
    ),
    (
        "Time to First Byte (ms)",
        "line_chart",
        r#"{"sources":[{"aggregation":"avg","label":"Average","name":"browser.web_vital.ttfb","type":"metric"}]}"#,
    ),
    (
        "Poor LCP Page Views",
        "bar_chart",
        r#"{"sources":[{"aggregation":"count","label":"Poor","name":"browser.web_vital.lcp","tagFilters":{"rating":"poor"},"type":"metric"}]}"#,
    ),
    (
        "LCP by Browser (ms)",
        "line_chart",
        r#"{"sources":[{"aggregation":"avg","groupBy":"browser.name","name":"browser.web_vital.lcp","type":"metric"}]}"#,
    ),
    (
        "Route Change Duration (ms)",
        "line_chart",
        r#"{"sources":[{"aggregation":"avg","label":"Average","name":"browser.route_timing.duration","type":"metric"},{"aggregation":"max","label":"Slowest","name":"browser.route_timing.duration","type":"metric"}]}"#,
    ),
    (
        "Route Change Duration by Page (ms)",
        "line_chart",
        r#"{"sources":[{"aggregation":"avg","groupBy":"url.path","name":"browser.route_timing.duration","type":"metric"}]}"#,
    ),
    (
        "Long Tasks",
        "bar_chart",
        r#"{"sources":[{"aggregation":"count","label":"Blocks of 50 ms or more","name":"browser.long_task.duration","type":"metric"}]}"#,
    ),
    (
        "Longest Main-Thread Block (ms)",
        "line_chart",
        r#"{"sources":[{"aggregation":"max","label":"Longest","name":"browser.long_task.duration","type":"metric"}]}"#,
    ),
    (
        "Long Tasks by Page",
        "bar_chart",
        r#"{"sources":[{"aggregation":"count","groupBy":"url.path","name":"browser.long_task.duration","type":"metric"}]}"#,
    ),
    (
        "Page Load (ms)",
        "line_chart",
        r#"{"sources":[{"aggregation":"avg","label":"Load event","name":"browser.page_load.duration","type":"metric"},{"aggregation":"avg","label":"DOM content loaded","name":"browser.page_load.dom_content_loaded","type":"metric"}]}"#,
    ),
];

fn is_original(w: &Widget) -> bool {
    ORIGINAL_WEB_PERFORMANCE
        .iter()
        .any(|(title, kind, config)| {
            *title == w.title
                && *kind == w.widget_type
                && serde_json::from_str::<Value>(config).is_ok_and(|c| c == w.config)
        })
}
fn current_title(title: &str) -> &str {
    if title == "Poor LCP Page Views" {
        "LCP Ratings"
    } else {
        title.strip_suffix(" (ms)").unwrap_or(title)
    }
}

fn upgrade_web_performance(def: &mut Definition, template: &[Widget]) -> bool {
    let before = marshal(def);
    let untouched = def.widgets.iter().filter(|w| is_original(w)).count();
    if untouched == 0 {
        return false;
    }
    if untouched == def.widgets.len() && def.widgets.len() == ORIGINAL_WEB_PERFORMANCE.len() {
        let ids: HashMap<&str, String> = def
            .widgets
            .iter()
            .map(|w| (current_title(&w.title), w.id.clone()))
            .collect();
        def.widgets = template
            .iter()
            .map(|t| {
                let mut w = t.clone();
                w.id = ids
                    .get(t.title.as_str())
                    .filter(|id| !id.is_empty())
                    .cloned()
                    .unwrap_or_else(widget_id);
                w
            })
            .collect();
    } else {
        for w in &mut def.widgets {
            if !is_original(w) {
                continue;
            }
            if let Some(replacement) = template.iter().find(|t| t.title == current_title(&w.title))
            {
                let id = std::mem::take(&mut w.id);
                *w = Widget {
                    id,
                    ..replacement.clone()
                };
            }
        }
    }
    marshal(def) != before
}

fn web_performance(db: &mut Connection) -> anyhow::Result<()> {
    const NAME: &str = "browser-performance-dashboard-percentiles";
    let tx = db.transaction()?;
    lock(&tx, 824737007)?;
    if marked(&tx, NAME)? {
        return Ok(());
    }
    let mut updated = 0;
    if let Some((_, _, definition)) = template(&tx, WEB_PERFORMANCE)? {
        let current = parse_definition(&definition)?.widgets;
        for (id, definition) in installed(&tx, WEB_PERFORMANCE)? {
            let mut def = parse_definition(&definition)
                .map_err(|e| anyhow::anyhow!("dashboard {id}: {e}"))?;
            if !upgrade_web_performance(&mut def, &current) {
                continue;
            }
            tx.execute(
                "UPDATE dashboards SET definition=?, updated_at=? WHERE id=?",
                params![marshal(&mut def), now(), id],
            )?;
            updated += 1;
        }
    }
    mark(&tx, NAME)?;
    tx.commit()?;
    if updated > 0 {
        monitoring::log(&format!(
            "Backfill: moved {updated} Web Performance dashboard(s) to percentiles"
        ));
    }
    Ok(())
}

fn not_found(e: &anyhow::Error) -> bool {
    e.downcast_ref::<std::io::Error>()
        .is_some_and(|e| e.kind() == std::io::ErrorKind::NotFound)
        || e.to_string().contains("404")
}

fn source_maps(app: &App) -> anyhow::Result<()> {
    let projects = app
        .db()
        .map_err(|e| anyhow::anyhow!("{e:?}"))?
        .prepare(
            "SELECT DISTINCT project_id FROM source_maps
             WHERE project_id NOT IN (SELECT project_id FROM source_map_flatten_migrations)",
        )?
        .query_map([], |r| r.get::<_, String>(0))?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    let mut migrated = 0;
    for project in projects {
        match flatten_project(app, &project) {
            Ok(()) => migrated += 1,
            Err(e) => monitoring::capture(format!("source map flatten: project {project}: {e}")),
        }
    }
    if migrated > 0 {
        monitoring::log(&format!(
            "source map flatten: migrated {migrated} project(s) to versionless layout"
        ));
    }
    Ok(())
}

fn flatten_project(app: &App, project: &str) -> anyhow::Result<()> {
    let rows = app
        .db()
        .map_err(|e| anyhow::anyhow!("{e:?}"))?
        .prepare(
            "SELECT s.file_name, s.storage_key FROM source_maps s
             JOIN (SELECT file_name, MAX(uploaded_at) AS mx FROM source_maps WHERE project_id = ? GROUP BY file_name) g
               ON s.file_name = g.file_name AND s.uploaded_at = g.mx
             WHERE s.project_id = ?",
        )?
        .query_map([project, project], |r| {
            Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    let mut seen = HashSet::new();
    for (file, old) in rows {
        let base = file.rsplit('/').next().unwrap_or_default();
        let base = if base.is_empty() { "." } else { base };
        if !seen.insert(base.to_string()) {
            continue;
        }
        let flat = format!("sourcemaps/{project}/{base}");
        if old == flat {
            continue;
        }
        match storage::read(&flat) {
            Ok(_) => continue,
            Err(e) if !not_found(&e) => return Err(e),
            Err(_) => {}
        }
        let data = match storage::read(&old) {
            Ok(data) => data,
            Err(e) if not_found(&e) => continue,
            Err(e) => return Err(e),
        };
        storage::write(&flat, &data)?;
        symbols::invalidate(std::path::Path::new(&flat));
    }
    app.db().map_err(|e| anyhow::anyhow!("{e:?}"))?.execute(
        "INSERT INTO source_map_flatten_migrations(project_id, migrated_at) VALUES(?,?)",
        params![project, now()],
    )?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn widget(title: &str, kind: &str, config: &str) -> Widget {
        Widget {
            id: widget_id(),
            title: title.into(),
            widget_type: kind.into(),
            config: serde_json::from_str(config).unwrap(),
        }
    }

    #[test]
    fn group_names_take_the_project_then_a_numeral() {
        let mut used = HashSet::new();
        let first = unique_group_name(&used, "Overview", "API");
        assert_eq!(first, "Overview");
        used.insert(first.to_lowercase());
        let second = unique_group_name(&used, "Overview", "API");
        assert_eq!(second, "Overview (API)");
        used.insert(second.to_lowercase());
        assert_eq!(
            unique_group_name(&used, "overview", "API"),
            "overview (API) 2"
        );
        let long = "x".repeat(150);
        used.insert(truncate(&long, 100));
        let name = unique_group_name(&used, &long, &"p".repeat(150));
        assert_eq!(name.chars().count(), 100);
        assert!(name.ends_with("p)"));
    }

    #[test]
    fn default_names_follow_go_unique_name() {
        let taken = ["web performance", "web performance · shop"];
        let pick = |n: &str| taken.contains(&n.to_lowercase().as_str());
        assert_eq!(
            unique_name(pick, "Web Performance", "Shop"),
            "Web Performance · Shop 2"
        );
        assert_eq!(
            unique_name(pick, "Web Performance", "  "),
            "Web Performance 2"
        );
        assert_eq!(unique_name(|_| false, " Web ", "Shop"), "Web");
    }

    #[test]
    fn otel_agent_sources_upgrade_only_untouched_single_sources() {
        let template = HashMap::from([(
            "system.cpu.utilization".to_string(),
            json!([{"type":"metric","name":"system.cpu.utilization","aggregation":"avg","complement":true}]),
        )]);
        let mut def = Definition {
            schema_version: 1,
            widgets: vec![
                widget(
                    "CPU",
                    "line_chart",
                    r#"{"sources":[{"type":"metric","name":"system.cpu.utilization"}],"unit":"%"}"#,
                ),
                widget(
                    "Edited",
                    "line_chart",
                    r#"{"sources":[{"type":"metric","name":"system.cpu.utilization","label":"mine"}]}"#,
                ),
                widget(
                    "Max",
                    "line_chart",
                    r#"{"sources":[{"name":"system.cpu.utilization","aggregation":"max"}]}"#,
                ),
            ],
        };
        assert!(upgrade_otel_agent(&mut def, &template).unwrap());
        assert_eq!(def.widgets[0].config["sources"][0]["complement"], true);
        assert_eq!(def.widgets[0].config["unit"], "%");
        assert_eq!(def.widgets[1].config["sources"][0]["label"], "mine");
        assert_eq!(def.widgets[2].config["sources"][0]["aggregation"], "max");
        assert!(!upgrade_otel_agent(&mut def, &template).unwrap());
    }

    #[test]
    fn filesystem_fix_needs_a_fixed_template() {
        let broken: Value = serde_json::from_str(BROKEN_FILESYSTEM_SOURCES).unwrap();
        let mut def = Definition {
            schema_version: 1,
            widgets: vec![Widget {
                config: json!({"sources": broken.clone()}),
                ..Default::default()
            }],
        };
        let still_broken = HashMap::from([(FILESYSTEM_METRIC.to_string(), broken)]);
        assert!(!fix_filesystem_source(&mut def, &still_broken).unwrap());
        let fixed = HashMap::from([(
            FILESYSTEM_METRIC.to_string(),
            json!([{"name": FILESYSTEM_METRIC, "tagFilters": {"mode": "rw"}}]),
        )]);
        assert!(fix_filesystem_source(&mut def, &fixed).unwrap());
        assert_eq!(
            def.widgets[0].config["sources"][0]["tagFilters"]["mode"],
            "rw"
        );
    }

    #[test]
    fn web_performance_replaces_an_untouched_dashboard_and_only_original_widgets_otherwise() {
        let template: Vec<Widget> = ["Largest Contentful Paint", "LCP Ratings", "New Widget"]
            .iter()
            .map(|t| widget(t, "line_chart", r#"{"sources":[{"name":"p75"}]}"#))
            .collect();
        let originals: Vec<Widget> = ORIGINAL_WEB_PERFORMANCE
            .iter()
            .map(|(t, k, c)| widget(t, k, c))
            .collect();
        let mut def = Definition {
            schema_version: 1,
            widgets: originals.clone(),
        };
        assert!(upgrade_web_performance(&mut def, &template));
        assert_eq!(def.widgets.len(), 3);
        assert_eq!(def.widgets[0].id, originals[0].id);
        assert_eq!(def.widgets[1].id, originals[5].id);
        assert!(def.widgets[2].id.starts_with("w_"));

        let mut edited = Definition {
            schema_version: 1,
            widgets: vec![originals[0].clone(), widget("Mine", "line_chart", "{}")],
        };
        assert!(upgrade_web_performance(&mut edited, &template));
        assert_eq!(edited.widgets[0].title, "Largest Contentful Paint");
        assert_eq!(edited.widgets[0].id, originals[0].id);
        assert_eq!(edited.widgets[1].title, "Mine");
        assert!(!upgrade_web_performance(&mut edited, &template));
    }

    #[test]
    fn ensure_widget_ids_replaces_invalid_and_duplicate_ids() {
        let mut def = Definition {
            schema_version: 1,
            widgets: vec![
                Widget {
                    id: "ok".into(),
                    ..Default::default()
                },
                Widget {
                    id: "ok".into(),
                    ..Default::default()
                },
                Widget {
                    id: "reorder".into(),
                    ..Default::default()
                },
                Widget {
                    id: "bad id".into(),
                    ..Default::default()
                },
            ],
        };
        ensure_widget_ids(&mut def);
        assert_eq!(def.widgets[0].id, "ok");
        assert!(def.widgets[1..].iter().all(|w| w.id.starts_with("w_")));
    }
}
