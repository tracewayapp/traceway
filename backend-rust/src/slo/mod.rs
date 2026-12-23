#[cfg(feature = "pgch")]
pub mod shards;
use super::*;
use std::collections::BTreeMap;
pub(crate) mod compute;
pub use compute::start;
#[cfg(feature = "pgch")]
use remote::Row;
#[cfg(not(feature = "pgch"))]
use rusqlite::Row;

/// The live replicas, as the shard leases count them: 1 until the first pass and on the embedded stores.
static INSTANCES: std::sync::atomic::AtomicI64 = std::sync::atomic::AtomicI64::new(1);
pub fn instances() -> i64 {
    INSTANCES.load(std::sync::atomic::Ordering::Relaxed)
}

pub fn agent(c: &Call) -> Option<(&'static str, bool)> {
    match (
        c.method.as_str(),
        c.path.split('/').collect::<Vec<_>>().as_slice(),
    ) {
        ("GET", ["slos"] | ["slos", _]) | ("POST", ["slos", "preview"] | ["slos", _, "series"]) => {
            Some(("", false))
        }
        ("POST", ["slos"]) => Some(("slos", true)),
        ("PUT" | "DELETE", ["slos", _]) => Some(("slos/:id", true)),
        _ => None,
    }
}
fn text<'a>(v: &'a Value, k: &str) -> &'a str {
    v[k].as_str().unwrap_or_default()
}
fn num(v: &Value, k: &str) -> i64 {
    v[k].as_i64().unwrap_or_default()
}
#[derive(Clone, Copy)]
pub(crate) enum Ty {
    Str,
    Num,
    Int,
    Bool,
}
use Ty::*;
fn fits(v: &Value, ty: Ty) -> bool {
    v.is_null()
        || match ty {
            Str => v.is_string(),
            Num => v.is_number(),
            Int => v.is_i64(),
            Bool => v.is_boolean(),
        }
}
/// Whether Go's decoder takes the document into a struct with these fields.
pub(crate) fn typed(v: &Value, fields: &[(&str, Ty)]) -> bool {
    (v.is_object() || v.is_null()) && fields.iter().all(|(k, ty)| fits(&v[*k], *ty))
}
fn decodes(kind: &str, v: &Value) -> bool {
    let list = |k: &str, ok: &dyn Fn(&Value) -> bool| {
        v[k].is_null() || v[k].as_array().is_some_and(|a| a.iter().all(ok))
    };
    match kind {
        "endpoint" => typed(
            v,
            &[
                ("endpoint", Str),
                ("good", Str),
                ("latencyThresholdMs", Num),
            ],
        ),
        "span" => {
            typed(
                v,
                &[
                    ("serviceName", Str),
                    ("name", Str),
                    ("kind", Int),
                    ("good", Str),
                    ("latencyThresholdMs", Num),
                ],
            ) && v["kind"].as_i64().is_none_or(|k| i32::try_from(k).is_ok())
                && list("attributes", &|a| typed(a, &[("key", Str), ("value", Str)]))
        }
        "task" => typed(v, &[("taskName", Str)]),
        "monitor" => typed(v, &[]) && list("checkIds", &|id| fits(id, Int)),
        "session" => typed(v, &[("appVersion", Str), ("includeMessages", Bool)]),
        _ => {
            typed(
                v,
                &[
                    ("type", Str),
                    ("query", Str),
                    ("metricName", Str),
                    ("aggregation", Str),
                    ("operator", Str),
                    ("threshold", Num),
                    ("missingIsBad", Bool),
                ],
            ) && (v["tags"].is_null()
                || v["tags"]
                    .as_object()
                    .is_some_and(|t| t.values().all(|x| fits(x, Str))))
        }
    }
}
fn config(req: &Value) -> Result<(Value, i64)> {
    let kind = text(req, "sliKind");
    if !matches!(
        kind,
        "endpoint" | "span" | "task" | "monitor" | "metric" | "session"
    ) {
        return Err(validation(
            "SLI kind must be one of: endpoint, span, task, monitor, metric, session.",
        ));
    }
    let Some(v) = req.get("sliConfig") else {
        return Err(validation("SLI configuration is required."));
    };
    if !decodes(kind, v) {
        return Err(validation("The SLI configuration is not valid JSON."));
    }
    let trimmed = |k| text(v, k).trim();
    let good = || match text(v, "good") {
        "availability" => Ok(0.),
        "latency" => v["latencyThresholdMs"]
            .as_f64()
            .filter(|x| *x > 0.)
            .ok_or_else(|| validation("Latency threshold must be above 0 ms.")),
        _ => Err(validation(
            "Good condition must be availability or latency.",
        )),
    };
    let mut step = 1;
    let cfg = match kind {
        "endpoint" => {
            json!({"endpoint":trimmed("endpoint"),"good":v["good"],"latencyThresholdMs":good()?})
        }
        "span" => {
            if !v["kind"].is_null() && !matches!(v["kind"].as_i64(), Some(0..=5)) {
                return Err(validation("Span kind must be between 0 and 5."));
            }
            let list = v["attributes"].as_array().map_or(&[][..], |a| a);
            if list.len() > 10 {
                return Err(validation("At most 10 attribute filters are allowed."));
            }
            let mut attrs = vec![];
            for a in list {
                let key = text(a, "key").trim();
                if key.is_empty() {
                    return Err(validation("Attribute filters need a key."));
                }
                if key.contains(['"', '\\']) || key.len() > 256 {
                    return Err(validation(
                        "Attribute keys cannot contain quotes or backslashes.",
                    ));
                }
                if text(a, "value").is_empty() {
                    return Err(validation("An attribute filter needs a value."));
                }
                attrs.push(json!({"key":key,"value":a["value"]}));
            }
            json!({"serviceName":trimmed("serviceName"),"name":trimmed("name"),"kind":v["kind"],"attributes":attrs,"good":v["good"],"latencyThresholdMs":good()?})
        }
        "task" => json!({"taskName":trimmed("taskName")}),
        "session" => {
            json!({"appVersion":trimmed("appVersion"),"includeMessages":v["includeMessages"]==true})
        }
        "monitor" => {
            let mut ids = vec![];
            if v["checkIds"].as_array().is_some_and(|a| a.len() > 50) {
                return Err(validation("At most 50 monitors are allowed."));
            }
            for id in v["checkIds"]
                .as_array()
                .into_iter()
                .flatten()
                .filter_map(Value::as_i64)
            {
                if id > 0 && !ids.contains(&id) {
                    ids.push(id)
                }
            }
            if ids.is_empty() {
                return Err(validation("Select at least one monitor."));
            }
            json!({"checkIds":ids})
        }
        _ => {
            let name = trimmed("metricName");
            let agg = text(v, "aggregation");
            let source = match text(v, "type") {
                "metric" => "",
                other => other,
            };
            let query = trimmed("query");
            let tags: std::collections::BTreeMap<String, String> = v["tags"]
                .as_object()
                .into_iter()
                .flatten()
                .map(|(k, x)| (k.clone(), x.as_str().unwrap_or_default().into()))
                .collect();
            if !source.is_empty() || !query.is_empty() {
                if !matches!(source, "promql" | "logql") {
                    return Err(validation("Choose promql or logql for a query source."));
                }
                if !name.is_empty() || !agg.is_empty() || !tags.is_empty() {
                    return Err(validation(
                        "Put metric names, filters and aggregations in the query.",
                    ));
                }
                if query.is_empty() {
                    return Err(validation("Query is required."));
                }
            } else {
                if name.is_empty() {
                    return Err(validation("Metric name is required."));
                }
                if !matches!(agg, "avg" | "min" | "max" | "sum" | "last" | "distribution") {
                    return Err(validation(
                        "Aggregation must be one of: avg, min, max, sum, last, distribution.",
                    ));
                }
                if let Some((_, max)) = client_metrics::catalog(name) {
                    if max != 0. && agg != "distribution" {
                        return Err(validation(
                            "Use Every observation for a client distribution metric.",
                        ));
                    }
                    if max == 0. && agg == "distribution" {
                        return Err(validation(
                            "Every observation requires a distribution metric, not a counter.",
                        ));
                    }
                }
                if agg == "distribution" && v["missingIsBad"] == true {
                    return Err(validation(
                        "Missing data cannot be counted as bad observations for a distribution.",
                    ));
                }
            }
            if !matches!(text(v, "operator"), "gt" | "gte" | "lt" | "lte") {
                return Err(validation("Operator must be one of: gt, gte, lt, lte."));
            }
            if !v["threshold"].is_number() {
                return Err(validation("Threshold is required."));
            }
            if tags.len() > 20 {
                return Err(validation("At most 20 tag filters are allowed."));
            }
            step = num(req, "bucketMinutes");
            if !matches!(step, 1 | 5 | 15 | 60) {
                return Err(validation("Slice length must be 1, 5, 15 or 60 minutes."));
            }
            if !source.is_empty() {
                json!({"type":source,"query":query,"tags":tags,"operator":v["operator"],"threshold":v["threshold"],"missingIsBad":v["missingIsBad"]==true})
            } else {
                json!({"metricName":name,"tags":tags,"aggregation":agg,"operator":v["operator"],"threshold":v["threshold"],"missingIsBad":v["missingIsBad"]==true})
            }
        }
    };
    Ok((cfg, step))
}
// Workers that predate query sources must fail on an unknown kind instead of
// scoring a query as an empty named metric during an upgrade or rollback.
const STORED_QUERY_KIND: &str = "metric_query";
fn stored_kind<'a>(kind: &'a str, cfg: &Value) -> &'a str {
    if kind == "metric" && matches!(cfg["type"].as_str(), Some("promql" | "logql")) {
        STORED_QUERY_KIND
    } else {
        kind
    }
}
fn row(r: &Row) -> rusqlite::Result<Value> {
    let n = |k: &str| r.get::<_, i64>(k);
    let s = |k: &str| r.get::<_, String>(k);
    let f = |k: &str| r.get::<_, Option<f64>>(k);
    let time = |k: &str| r.get::<_, Option<String>>(k).map(|d| d.map(display_date));
    Ok(
        json!({"id":n("id")?,"projectId":s("project_id")?,"name":s("name")?,"description":s("description")?,
 "sliKind":s("sli_kind").map(|k|if k==STORED_QUERY_KIND{"metric".into()}else{k})?,"sliConfig":r.get::<_, crate::go_json::Column>("sli_config").map(|c| c.0)?,"targetPercent":f("target_percent")?,"windowDays":n("window_days")?,
 "bucketMinutes":n("bucket_minutes")?,"enabled":r.get::<_,bool>("enabled")?,"status":s("status")?,
 "currentSli":f("current_sli")?,"budgetRemaining":f("budget_remaining")?,"burnRate1h":f("burn_rate_1h")?,"burnRate6h":f("burn_rate_6h")?,
 "computedAt":time("computed_at")?,"historyFrom":time("history_from")?,"lastBucketAt":time("last_bucket_at")?,"sliSince":time("sli_since")?,
 "revision":n("revision")?,"createdBy":r.get::<_,Option<i64>>("created_by")?,"createdAt":time("created_at")?,"updatedAt":time("updated_at")?}),
    )
}
fn item(db: &Connection, p: &str, id: i64) -> Result {
    db.query_row(
        "SELECT * FROM slos WHERE project_id=? AND id=?",
        params![p, id],
        row,
    )
    .optional()?
    .ok_or_else(|| err(404, "SLO not found"))
}
fn manage(app: &App, c: &Call, p: &str, user: i64) -> Result {
    let method = c.method.as_str();
    let mut path = c.path.split('/').skip(1);
    let part = path.next().unwrap_or_default();
    let id = if matches!(part, "" | "preview" | "breached-count") {
        0
    } else {
        part.parse::<i64>()
            .ok()
            .filter(|n| *n > 0)
            .ok_or_else(|| err(400, "Invalid SLO id"))?
    };
    let req: Value = if matches!(method, "POST" | "PUT") {
        use gobind::Go::{Flag, Float, Int, Text};
        let (name, fields): (&str, gobind::Fields) = if c.path.ends_with("/series") {
            let fields = &[
                ("fromDate", Text),
                ("toDate", Text),
                ("intervalMinutes", Int),
            ];
            ("sloSeriesRequest", fields)
        } else if part == "preview" {
            (
                "sloPreviewRequest",
                &[("sliKind", Text), ("bucketMinutes", Int)],
            )
        } else {
            let fields = &[
                ("name", Text),
                ("description", Text),
                ("sliKind", Text),
                ("targetPercent", Float),
                ("windowDays", Int),
                ("bucketMinutes", Int),
                ("enabled", Flag),
            ];
            ("sloRequest", fields)
        };
        gobind::bind(&c.body, name, fields).map_err(|_| invalid())?;
        parse(&c.body)?
    } else {
        Value::Null
    };
    if path.next() == Some("series") {
        return compute::series(app, p, id, &req);
    }
    let fields: &[(&str, Ty)] = if part == "preview" {
        &[("sliKind", Str), ("bucketMinutes", Int)]
    } else {
        &[
            ("name", Str),
            ("description", Str),
            ("sliKind", Str),
            ("targetPercent", Num),
            ("windowDays", Int),
            ("bucketMinutes", Int),
            ("enabled", Bool),
        ]
    };
    if !typed(&req, fields) {
        return Err(invalid());
    }
    if part == "preview" {
        let (cfg, step) = config(&req)?;
        compute::validate(&cfg, step)?;
        return compute::preview(app, p, text(&req, "sliKind"), &cfg, step * 60);
    }
    if part == "breached-count" {
        return Ok(
            json!({"count":app.read()?.query_row("SELECT COUNT(*) FROM slos WHERE project_id=? AND enabled=true AND status='breached'",[p],|r|r.get::<_,i64>(0))?}),
        );
    }
    let _publish = if method == "GET" {
        None
    } else {
        Some(app.slo_publish.guard())
    };
    let mut db = app.serve(c)?;
    let tx = db.transaction()?;
    if method == "GET" && id == 0 {
        let list = tx
            .prepare("SELECT * FROM slos WHERE project_id=? ORDER BY name,id")?
            .query_map([p], row)?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        return Ok(json!({"slos":list}));
    }
    let old = if id > 0 {
        item(&tx, p, id)?
    } else {
        Value::Null
    };
    if matches!(method, "GET" | "DELETE") {
        let rules = monitor::list(&tx, "notification-rules", p)?["rules"]
            .as_array()
            .into_iter()
            .flatten()
            .filter(|r| text(r, "ruleType").starts_with("slo_") && num(&r["config"], "sloId") == id)
            .cloned()
            .collect::<Vec<_>>();
        if method == "GET" {
            return Ok(json!({"rules":rules,"slo":old}));
        }
        for rule in rules {
            let rid = num(&rule, "id");
            for page in tx
                .prepare(
                    "SELECT id FROM pages WHERE project_id=? AND rule_id=? AND status<>'resolved'",
                )?
                .query_map(params![p, rid], |r| r.get::<_, i64>(0))?
                .collect::<rusqlite::Result<Vec<_>>>()?
            {
                let t = now();
                tx.execute("UPDATE pages SET status='resolved',resolved_at=?,updated_at=?,next_escalation_at=NULL WHERE id=?",params![t,t,page])?;
                tx.execute("UPDATE notification_outbox SET status='cancelled' WHERE cancel_key=? AND status='pending'",[format!("page:{page}")])?;
            }
            tx.execute(
                "DELETE FROM notification_rules WHERE id=? AND project_id=?",
                params![rid, p],
            )?;
        }
        tx.execute(
            "DELETE FROM slos WHERE project_id=? AND id=?",
            params![p, id],
        )?;
        tx.commit()?;
        drop(db);
        if let Err(e) = compute::clear(app, p, id) {
            monitoring::capture_error("failed to delete buckets of a deleted SLO", &e.1)
        }
        return Ok(json!({"deleted":true}));
    }
    let name = text(&req, "name").trim();
    let desc = text(&req, "description").trim();
    if name.is_empty() {
        return Err(validation("Name is required."));
    }
    if name.len() > 200 {
        return Err(validation("Name must be 200 characters or fewer."));
    }
    if desc.len() > 2000 {
        return Err(validation("Description must be 2000 characters or fewer."));
    }
    let target = req["targetPercent"]
        .as_f64()
        .filter(|t| *t > 0. && *t < 100.)
        .ok_or_else(|| validation("Target must be above 0 and below 100 percent."))?;
    let days = num(&req, "windowDays");
    if !matches!(days, 7 | 30 | 90) {
        return Err(validation("Window must be 7, 30 or 90 days."));
    }
    let (cfg, step) = config(&req)?;
    compute::validate(&cfg, step)?;
    for check in cfg["checkIds"].as_array().into_iter().flatten() {
        if !tx
            .prepare("SELECT 1 FROM synthetic_checks WHERE project_id=? AND id=?")?
            .exists(params![p, check.as_i64()])?
        {
            return Err(validation(&format!(
                "Monitor {check} was not found in this project."
            )));
        }
    }
    let kind = text(&req, "sliKind");
    let stored = stored_kind(kind, &cfg);
    let enabled = req["enabled"].as_bool().unwrap_or(old["enabled"] != false);
    let t = now();
    let changed = id != 0
        && (old["sliKind"] != kind || old["sliConfig"] != cfg || old["bucketMinutes"] != step);
    let id = if id == 0 {
        tx.query_row("INSERT INTO slos(project_id,name,description,sli_kind,sli_config,target_percent,window_days,bucket_minutes,enabled,created_by,sli_since,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?) RETURNING id",params![p,name,desc,stored,cfg,target,days,step,enabled,user,t,t,t],|r|r.get::<_,i64>(0))?
    } else {
        let reset = if changed {
            ",status='no_data',current_sli=NULL,budget_remaining=NULL,burn_rate_1h=NULL,burn_rate_6h=NULL,computed_at=NULL,history_from=NULL,last_bucket_at=NULL,gap_from=NULL,gap_to=NULL"
        } else {
            ""
        };
        tx.execute(&format!("UPDATE slos SET name=?,description=?,sli_kind=?,sli_config=?,target_percent=?,window_days=?,bucket_minutes=?,enabled=?,updated_at=?,revision=revision+1{reset} WHERE project_id=? AND id=?"),params![name,desc,stored,cfg,target,days,step,enabled,t,p,id])?;
        if changed {
            tx.execute("UPDATE slos SET sli_since=? WHERE id=?", params![t, id])?;
        }
        id
    };
    let mut result = item(&tx, p, id)?;
    if c.method == "POST" {
        // As it was written: PostgreSQL gives the keys back in jsonb's order.
        result["sliConfig"] = cfg;
    }
    tx.commit()?;
    drop(db);
    let _ = app.slo_wake.try_send(());
    Ok(result)
}
pub fn handle(app: &App, c: &Call, p: &account::Project, user: &auth::Identity) -> Result {
    let Some((_, write)) = agent(c) else {
        return Err(err(404, "Not found"));
    };
    if matches!(c.path.as_str(), "slos/preview" | "slos/breached-count")
        && !matches!(
            (c.path.as_str(), c.method.as_str()),
            ("slos/preview", "POST") | ("slos/breached-count", "GET")
        )
    {
        return Err(err(404, "Not found"));
    }
    let action = || manage(app, c, &p.id, user.id);
    if !write {
        return action();
    }
    if p.readonly {
        return Err(err(403, "Access denied"));
    }
    action()
}
