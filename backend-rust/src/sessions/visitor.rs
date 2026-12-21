use super::*;
use plan::field;
use std::collections::{BTreeMap, BTreeSet};
#[derive(Default, Deserialize)]
#[serde(default)]
struct Filter {
    key: String,
    value: String,
    exclude: bool,
    contains: bool,
}
#[derive(Default)]
struct Path {
    routes: Vec<String>,
    before: bool,
    ended: bool,
    hits: u16,
    suggestions: BTreeSet<String>,
}
pub fn query(app: &App, c: &Call, p: &str) -> Result {
    let q = |key| get(&c.query, key);
    let (a, b) = match (date(q("from")), date(q("to"))) {
        (Ok(a), Ok(b)) if a < b => (a, b),
        _ => {
            return Err(err(
                400,
                "from and to must be RFC 3339 times, from before to",
            ));
        }
    };
    if b - a > Delta::days(90) {
        return Err(validation("Choose a period of 90 days or less."));
    }
    let max = match q("depth") {
        "" | "5" => 5,
        "10" => 10,
        "20" => 20,
        "all" => 200001,
        _ => return Err(err(400, "Choose a depth of 5, 10, 20, or all.")),
    };
    let event = q("event").trim();
    if c.visitor_filters.len() + usize::from(!event.is_empty()) > 16 {
        return Err(err(400, "Choose at most 16 session filters."));
    }
    let mut filters = Vec::new();
    if !event.is_empty() {
        filters.push(Filter {
            key: "event.name".into(),
            value: event.into(),
            ..Default::default()
        })
    }
    for raw in &c.visitor_filters {
        let mut f: Filter = crate::go_json::from_str(raw)
            .ok()
            .filter(|v: &Filter| !v.key.trim().is_empty())
            .ok_or_else(|| err(400, "Each filter needs an attribute key."))?;
        if f.contains {
            f.value = f.value.to_lowercase()
        }
        filters.push(f);
    }
    let mask = filters
        .iter()
        .enumerate()
        .fold(0u16, |mask, (i, f)| mask | (u16::from(!f.exclude) << i));
    let key = match q("suggest") {
        "keys" | "" => "",
        "values" if !q("key").trim().is_empty() => q("key").trim(),
        "values" => return Err(err(400, "Choose an attribute key.")),
        _ => return Err(err(400, "Choose key or value suggestions.")),
    };
    let suggest = !q("suggest").is_empty();
    let search = q("search").to_lowercase();
    let needs = suggest || filters.iter().any(|f| f.key != "event.name");
    let mut paths: BTreeMap<String, Path> = BTreeMap::new();
    let mut size = 0;
    let mut count = 0;
    let clock = Instant::now();
    let limit =
        || validation("The selected period has too much data to load. Choose a shorter period.");
    let db = app.view(Some(clock + Duration::from_secs(15)))?;
    let attr = |k| timeline::field("log_attributes", k);
    let session = attr("session.id");
    let event = attr("event.name");
    let route = attr("http.route");
    let attrs = if needs { "log_attributes" } else { "'{}'" };
    let extra = if !needs && filters.is_empty() {
        ""
    } else {
        " OR timestamp>=?1"
    };
    let sql = format!(
        "SELECT sid,ev,route,timestamp<?1,{attrs} FROM (SELECT id,timestamp,{session} AS sid,coalesce({event},'') AS ev,coalesce({route},'') AS route,log_attributes FROM log_records WHERE project_id=?2 AND timestamp>=?3 AND timestamp<?4) events WHERE sid<>'' AND ((ev='page_view' AND trim(route)<>'') OR ev IN ('session.start','session.end'){extra}) ORDER BY timestamp,ev='session.end',id LIMIT 200001"
    );
    let mut stmt = db.prepare(&sql)?;
    let mut rows = stmt.query(telemetry::params![
        stamp(a),
        p,
        stamp(a - Delta::minutes(65)),
        stamp(b)
    ])?;
    while let Some(row) = rows.next()? {
        let id: String = row.get(0)?;
        let ev: String = row.get(1)?;
        let route: String = row.get(2)?;
        let before: bool = row.get(3)?;
        let raw: String = row.get(4)?;
        size += id.len() + ev.len() + route.len() + if needs { raw.len() } else { 0 };
        count += 1;
        if count > 200000 || size > 16 * 1024 * 1024 || clock.elapsed() > Duration::from_secs(15) {
            return Err(limit());
        }
        let route = route.trim();
        let path = paths.entry(id).or_default();
        if !before && (needs || !filters.is_empty()) {
            let attrs: Value = crate::go_json::from_str(&raw).map_err(internal)?;
            for (i, f) in filters.iter().enumerate() {
                let v = if f.key == "event.name" {
                    (!ev.is_empty()).then_some(ev.as_str())
                } else {
                    attrs[&f.key].as_str()
                };
                if v.is_some_and(|s| {
                    if f.contains {
                        s.to_lowercase().contains(&f.value)
                    } else {
                        s == f.value
                    }
                }) {
                    path.hits |= 1 << i
                }
            }
            if suggest {
                if key.is_empty() {
                    for (k, v) in attrs.as_object().into_iter().flatten() {
                        if v != "" {
                            path.suggestions.insert(k.clone());
                        }
                    }
                } else {
                    let v = field(&attrs, key);
                    if !v.is_empty() && v.to_lowercase().contains(&search) {
                        path.suggestions.insert(v.into());
                    }
                }
            }
        }
        match ev.as_str() {
            "session.start" => path.before |= before,
            "session.end" => path.ended = !before,
            "page_view" if !route.is_empty() => {
                path.before |= before;
                if !path.before && path.routes.len() < max {
                    path.routes.push(route.to_string());
                }
                path.ended = false;
            }
            _ => (),
        }
    }
    let cohort: Vec<_> = paths
        .into_values()
        .filter(|x| !x.before && !x.routes.is_empty() && x.hits == mask)
        .collect();
    if suggest {
        let mut values: BTreeSet<_> = cohort.into_iter().flat_map(|x| x.suggestions).collect();
        for f in filters {
            if key.is_empty() && f.key != "event.name" {
                values.remove(&f.key);
            } else if f.key == key && !f.contains && !f.exclude {
                values.remove(&f.value);
            }
        }
        let mut values: Vec<_> = values.into_iter().collect();
        if key.is_empty() {
            values.sort_by_key(|s| match s.as_str() {
                "event.name" => 0,
                "user.id" => 1,
                _ => 2,
            })
        }
        values.truncate(100);
        return Ok(json!({"sessions":0,"nodes":null,"links":null,"suggestions":values}));
    }
    Ok(aggregate(&cohort, max))
}
fn aggregate(cohort: &[Path], max: usize) -> Value {
    let steps = cohort
        .iter()
        .map(|x| (x.routes.len() + usize::from(x.ended)).min(max))
        .max()
        .unwrap_or_default();
    let mut counts = vec![BTreeMap::new(); steps];
    let mut exits = vec![0; steps];
    for path in cohort {
        for (i, r) in path.routes.iter().enumerate() {
            *counts[i].entry(r).or_insert(0usize) += 1;
        }
        if path.ended && path.routes.len() < max {
            exits[path.routes.len()] += 1
        }
    }
    let mut nodes = vec![];
    let mut ids = vec![BTreeMap::new(); steps];
    for (i, column) in counts.into_iter().enumerate() {
        let mut routes: Vec<_> = column.into_iter().collect();
        routes.sort_by_key(|(_, n)| std::cmp::Reverse(*n));
        let mut other = 0;
        for (rank, (r, n)) in routes.into_iter().enumerate() {
            ids[i].insert(r, nodes.len());
            if rank < 6 {
                nodes.push(json!({"step":i+1,"kind":"route","route":r,"sessions":n}));
            } else {
                other += n
            }
        }
        if other > 0 {
            nodes.push(json!({"step":i+1,"kind":"other","sessions":other}));
        }
        if exits[i] > 0 {
            let n = exits[i];
            exits[i] = nodes.len();
            nodes.push(json!({"step":i+1,"kind":"exit","sessions":n}));
        }
    }
    let mut links = BTreeMap::new();
    for path in cohort {
        let mut prev = None;
        for (i, r) in path.routes.iter().enumerate() {
            let id = ids[i][r];
            if let Some(from) = prev {
                *links.entry((from, id)).or_insert(0usize) += 1
            }
            prev = Some(id);
        }
        if path.ended && path.routes.len() < max {
            *links
                .entry((prev.unwrap(), exits[path.routes.len()]))
                .or_default() += 1;
        }
    }
    let links: Vec<_> = links
        .into_iter()
        .map(|((source, target), count)| json!({"source":source,"target":target,"sessions":count}))
        .collect();
    json!({"sessions":cohort.len(),"nodes":nodes,"links":links,"suggestions":null})
}
