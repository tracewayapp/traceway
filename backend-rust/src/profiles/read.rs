use super::*;
use gobind::Go;

fn grouped(app: &App, p: &str, s: details::Search) -> Result {
    let (a, b) = s.times()?;
    let step = ((b - a).num_seconds() / 16).max(1);
    let mut groups = BTreeMap::new();
    let db = app.view(None)?;
    let time = telemetry::epoch("recorded_at");
    let mut stmt=db.prepare(&format!("SELECT service_name,profile_type,unit,is_gauge,sample_count,total_value,{time},profiles.recorded_at FROM profiles WHERE project_id=? AND recorded_at BETWEEN ? AND ? ORDER BY profiles.recorded_at"))?;
    let mut rows = stmt.query(telemetry::params![p, stamp(a), stamp(b)])?;
    while let Some(row) = rows.next()? {
        let service: String = row.get(0)?;
        if !service.to_lowercase().contains(&s.search.to_lowercase()) {
            continue;
        }
        let typ: String = row.get(1)?;
        let unit: String = row.get(2)?;
        let is_gauge: i64 = row.get(3)?;
        let n: i64 = row.get(4)?;
        let total: i64 = row.get(5)?;
        let at: i64 = row.get(6)?;
        let index = (at.div_euclid(step) - a.timestamp().div_euclid(step)).clamp(0, 15) as usize;
        let item=groups.entry((service.clone(),typ.clone())).or_insert_with(||json!({"serviceName":service,"type":typ,"unit":unit,"isGauge":is_gauge!=0,"profileCount":0,"sampleCount":0,"totalValue":0,"lastSeen":null,"sparkline":vec![0;16]}));
        for (k, v) in [
            ("profileCount", 1),
            ("sampleCount", n),
            ("totalValue", total),
        ] {
            item[k] = json!(item[k].as_i64().unwrap_or_default().wrapping_add(v));
        }
        item["sparkline"][index] = json!(
            item["sparkline"][index]
                .as_i64()
                .unwrap_or_default()
                .wrapping_add(total)
        );
        item["lastSeen"] = json!(display_date(row.get(7)?));
    }
    let order = match s.order_by.as_str() {
        "sample_count" => "sampleCount",
        "profile_count" => "profileCount",
        "last_seen" => "lastSeen",
        _ => "totalValue",
    };
    s.paginate(groups.into_values().collect(), order)
}
#[derive(Default)]
struct Node {
    value: i64,
    own: i64,
    children: BTreeMap<String, Node>,
}
impl Node {
    fn render(self, name: String) -> Value {
        let mut v = json!({"name":name,"value":self.value,"self":self.own});
        if !self.children.is_empty() {
            let mut list = self.children.into_iter().collect::<Vec<_>>();
            list.sort_by_key(|(_, child)| std::cmp::Reverse(child.value));
            v["children"] = Value::Array(list.into_iter().map(|(k, n)| n.render(k)).collect());
        }
        v
    }
}
fn flame(stacks: &Stacks) -> Value {
    let mut root = Node::default();
    let mut count = 0;
    for (frames, &v) in stacks {
        let mut node = &mut root;
        node.value = node.value.wrapping_add(v);
        for (i, frame) in frames.iter().take(256).enumerate() {
            if count >= 60000 && !node.children.contains_key(frame) {
                break;
            }
            node = node.children.entry(frame.clone()).or_insert_with(|| {
                count += 1;
                Node::default()
            });
            node.value = node.value.wrapping_add(v);
            if i + 1 == frames.len().min(256) {
                node.own = node.own.wrapping_add(v)
            }
        }
    }
    root.render("root".into())
}
fn top(stacks: &Stacks, limit: usize) -> Value {
    let mut totals = BTreeMap::new();
    let mut total = 0i64;
    for (frames, &v) in stacks {
        total = total.wrapping_add(v);
        for name in frames.iter().collect::<BTreeSet<_>>() {
            let stat = totals.entry(name).or_insert((0i64, 0i64));
            if Some(name) == frames.last() {
                stat.0 = stat.0.wrapping_add(v)
            }
            stat.1 = stat.1.wrapping_add(v);
        }
    }
    let pct = |n: i64| {
        if total > 0 {
            n as f64 / total as f64 * 100.
        } else {
            0.
        }
    };
    let mut stats = totals.into_iter().collect::<Vec<_>>();
    stats.sort_by_key(|(_, v)| std::cmp::Reverse(*v));
    Value::Array(stats.into_iter().take(limit).map(|(name,(flat,cum))|json!({"name":name,"flat":flat,"cum":cum,"flatPct":pct(flat),"cumPct":pct(cum)})).collect())
}
#[derive(Default)]
struct Group {
    count: usize,
    sum: f64,
    points: BTreeMap<i64, (f64, usize)>,
}
impl Group {
    fn points(&self, gauge: bool, scale: f64) -> Value {
        Value::Array(self.points.iter().map(|(t,(sum,count))|json!({"timestamp":DateTime::from_timestamp(*t,0),"value":sum/if gauge{*count as f64}else{scale}})).collect())
    }
}
macro_rules! request {
    ($($extra:expr),*) => {
        &[
            ("fromDate", Go::Time),
            ("toDate", Go::Time),
            ("serviceName", Go::Text),
            $($extra),*
        ]
    };
}
const GROUPED: gobind::Fields = &[
    ("fromDate", Go::Time),
    ("toDate", Go::Time),
    ("orderBy", Go::Text),
    ("sortDirection", Go::Text),
    ("search", Go::Text),
    ("pagination", gobind::PAGE),
];
const TYPES: gobind::Fields = request![];
const NAMED: gobind::Fields = request![("type", Go::Text)];
const GRAPH: gobind::Fields = request![
    ("type", Go::Text),
    ("unit", Go::Text),
    ("isGauge", Go::Flag),
    ("labels", Go::Dict),
    ("appVersion", Go::Text),
    ("serverName", Go::Text)
];
const TOP: gobind::Fields = request![
    ("type", Go::Text),
    ("isGauge", Go::Flag),
    ("labels", Go::Dict),
    ("limit", Go::Int),
    ("appVersion", Go::Text),
    ("serverName", Go::Text)
];
const SERIES: gobind::Fields = request![
    ("type", Go::Text),
    ("isGauge", Go::Flag),
    ("intervalMinutes", Go::Int),
    ("labels", Go::Dict),
    ("appVersion", Go::Text),
    ("serverName", Go::Text),
    ("normalize", Go::Flag)
];
const BREAKDOWN: gobind::Fields = request![
    ("type", Go::Text),
    ("isGauge", Go::Flag),
    ("intervalMinutes", Go::Int),
    ("labels", Go::Dict),
    ("appVersion", Go::Text),
    ("serverName", Go::Text),
    ("normalize", Go::Flag),
    ("dimension", Go::Text),
    ("limit", Go::Int)
];
pub fn query(app: &App, c: &Call, p: &str) -> Result<Response> {
    let op = &c.path[9..];
    let (name, fields) = match op {
        "grouped" => ("ProfileGroupedRequest", GROUPED),
        "types" => ("ProfileTypesRequest", TYPES),
        "dimensions" => ("ProfileDimensionsRequest", NAMED),
        "labels" => ("ProfileLabelsRequest", NAMED),
        "top" => ("ProfileTopFunctionsRequest", TOP),
        "series" => ("ProfileSeriesRequest", SERIES),
        "series/breakdown" => ("ProfileSeriesBreakdownRequest", BREAKDOWN),
        _ => ("ProfileFlameGraphRequest", GRAPH),
    };
    let body = gobind::bind(&c.body, name, fields)?;
    let s: details::Search = serde_json::from_value(body.clone()).map_err(|_| invalid())?;
    if op == "grouped" {
        return Ok(Json(grouped(app, p, s)?).into_response());
    }
    let field = |k| text(&body, k);
    let service = field("serviceName");
    let typ = field("type");
    let dim = field("dimension");
    let limit = body["limit"].as_u64().unwrap_or_default() as usize;
    let breakdown = op == "series/breakdown";
    let gauge = body["isGauge"] == true;
    if service.is_empty() && op == "types" {
        return Err(err(400, "serviceName is required"));
    }
    if breakdown && (service.is_empty() || typ.is_empty() || dim.is_empty()) {
        return Err(err(400, "serviceName, type and dimension are required"));
    }
    if service.is_empty() || typ.is_empty() && op != "types" {
        return Err(err(400, "serviceName and type are required"));
    }
    let (_, allowed) = project(app, p)?;
    if body["labels"].as_object().is_some_and(|o| {
        o.keys()
            .any(|k| k.chars().count() > 100 || !allowed.contains(k))
    }) {
        return Err(err(
            400,
            "label filter key is not in the project's profile label allowlist",
        ));
    }
    if field("appVersion").chars().count() > 200 || field("serverName").chars().count() > 200 {
        return Err(err(
            400,
            "appVersion and serverName must be at most 200 characters",
        ));
    }
    if breakdown
        && !matches!(dim, "app_version" | "server_name")
        && dim.strip_prefix("label:").is_none_or(str::is_empty)
    {
        return Err(err(500, ""));
    }
    let (a, b) = s.times()?;
    let step = body["intervalMinutes"]
        .as_i64()
        .unwrap_or(1)
        .max(1)
        .checked_mul(60)
        .ok_or_else(invalid)?;
    let scale = if body["normalize"] == true {
        step as f64
    } else {
        1.
    };
    let mut versions = BTreeSet::new();
    let mut hosts = BTreeSet::new();
    let mut labels: BTreeMap<String, BTreeSet<String>> = BTreeMap::new();
    let mut types = BTreeMap::new();
    let mut groups: BTreeMap<String, Group> = BTreeMap::new();
    let mut stacks = Stacks::new();
    // A gauge counts what is there now: the last profile of each server.
    let mut latest = HashMap::<String, String>::new();
    let until = (op == "labels").then(|| Instant::now() + Duration::from_secs(10));
    let db = app.view(until)?;
    let graph = matches!(op, "top" | "flamegraph" | "pprof");
    let frame = if graph { "st.stack" } else { "'[]'" };
    let join = if !graph {
        ""
    } else if cfg!(feature = "pgch") {
        // A stack is stored again until its parts merge. ANY INNER would keep one sample of each stack too.
        "LEFT SEMI JOIN profiling_stacks st ON st.project_id=s.project_id AND st.service_name=s.service_name AND st.stack_hash=s.stack_hash"
    } else {
        "JOIN profiling_stacks st ON st.project_id=s.project_id AND st.service_name=s.service_name AND st.stack_hash=s.stack_hash"
    };
    let when = telemetry::epoch("s.start_time");
    let mut stmt=db.prepare(&format!("SELECT s.type,s.unit,s.is_gauge,s.server_name,s.app_version,s.labels,s.value,{when},{frame},s.profile_id FROM profiling_samples s {join} WHERE s.project_id=? AND s.service_name=? AND s.start_time BETWEEN ? AND ? AND (?='types' OR s.type=?) ORDER BY s.start_time DESC"))?;
    let mut rows = stmt.query(telemetry::params![p, service, stamp(a), stamp(b), op, typ])?;
    while let Some(row) = rows.next()? {
        if op == "types" {
            let t: String = row.get(0)?;
            types.insert(
                t.clone(),
                json!({"type":t,"unit":row.get::<_,String>(1)?,"isGauge":row.get::<_,i64>(2)?!=0}),
            );
            continue;
        }
        let host: String = row.get(3)?;
        let version: String = row.get(4)?;
        if op == "dimensions" {
            if !host.is_empty() {
                hosts.insert(host);
            }
            if !version.is_empty() {
                versions.insert(version);
            }
            continue;
        }
        let attrs: Value = row.get::<_, crate::go_json::Column>(5)?.0;
        if op == "labels" {
            for key in &allowed {
                let value = text(&attrs, key);
                if !value.is_empty() {
                    let values = labels.entry(key.clone()).or_default();
                    if values.len() < 1000 {
                        values.insert(value.to_string());
                    }
                }
            }
            continue;
        }
        if !field("appVersion").is_empty() && field("appVersion") != version
            || !field("serverName").is_empty() && field("serverName") != host
            || body["labels"]
                .as_object()
                .is_some_and(|f| f.iter().any(|(k, v)| attrs[k] != *v))
        {
            continue;
        }
        let v: i64 = row.get(6)?;
        if graph {
            if gauge {
                let id: String = row.get(9)?;
                if *latest.entry(host).or_insert_with(|| id.clone()) != id {
                    continue;
                }
            }
            let frames: Value = row.get::<_, crate::go_json::Column>(8)?.0;
            let sum = stacks
                .entry(serde_json::from_value(frames).map_err(internal)?)
                .or_default();
            *sum = sum.wrapping_add(v);
        } else {
            let key = if breakdown {
                match dim {
                    "app_version" => version,
                    "server_name" => host,
                    _ => text(&attrs, dim.strip_prefix("label:").ok_or_else(invalid)?).to_owned(),
                }
            } else {
                String::new()
            };
            if breakdown && key.is_empty() {
                continue;
            }
            let t = row.get::<_, i64>(7)?;
            let group = groups.entry(key).or_default();
            group.count += 1;
            group.sum += v as f64;
            let point = group.points.entry(t.div_euclid(step) * step).or_default();
            point.0 += v as f64;
            point.1 += 1;
        }
    }
    let result = match op {
        "types" => Value::Array(types.into_values().collect()),
        "labels" => json!(labels),
        "dimensions" => json!({"appVersions":versions,"serverNames":hosts}),
        "top" => top(&stacks, if limit == 0 { 25 } else { limit.min(200) }),
        "pprof" => return pprof::download(service, typ, field("unit"), &stacks),
        "flamegraph" => flame(&stacks),
        "series/breakdown" => {
            let mut groups = groups.into_iter().collect::<Vec<_>>();
            let score = |g: &Group| if gauge { g.sum / g.count as f64 } else { g.sum };
            groups.sort_by(|a, b| score(&b.1).total_cmp(&score(&a.1)));
            Value::Array(
                groups
                    .into_iter()
                    .take(if limit == 0 { 8 } else { limit.min(20) })
                    .map(|(key, g)| json!({"key":key,"points":g.points(gauge,scale)}))
                    .collect(),
            )
        }
        _ => groups.remove("").unwrap_or_default().points(gauge, scale),
    };
    Ok(Json(result).into_response())
}
