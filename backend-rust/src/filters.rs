use super::*;
#[cfg(feature = "pgch")]
use crate::remote::Row;
#[cfg(not(feature = "pgch"))]
use rusqlite::Row;
use std::collections::BTreeMap;

fn page(s: &str) -> bool {
    matches!(s, "logs" | "spans")
}
fn query(page: &str, s: &str) -> Result<String> {
    let s = s.trim().trim_start_matches('?');
    if s.contains(';')
        || s.match_indices('%').any(|(i, _)| {
            !s.as_bytes()
                .get(i + 1..i + 3)
                .is_some_and(|v| v.iter().all(u8::is_ascii_hexdigit))
        })
    {
        return Err(validation("Query is not a valid URL query string"));
    }
    let mut keys = BTreeMap::<_, Vec<_>>::new();
    for (key, value) in url::form_urlencoded::parse(s.as_bytes()) {
        let allowed = match key.as_ref() {
            "preset" | "from" | "to" | "service" | "attr" | "chart" | "chartView" | "chartAgg" => {
                true
            }
            "search" | "searchType" | "minSeverity" | "traceId" | "spanId" | "scopeName"
            | "body" => page == "logs",
            "name" | "kind" | "status" | "minMs" | "maxMs" | "trace" => page == "spans",
            _ => false,
        };
        if allowed && !value.is_empty() {
            keys.entry(key).or_default().push(value)
        }
    }
    if keys.is_empty() {
        return Err(validation(
            "There is nothing to save: add a filter, a search or a chart first",
        ));
    }
    let mut out = url::form_urlencoded::Serializer::new(String::new());
    for (key, values) in keys {
        for v in values {
            out.append_pair(&key, &v);
        }
    }
    let encoded = out.finish().replace('*', "%2A").replace("%7E", "~");
    if encoded.len() > 8192 {
        return Err(validation(
            "These filters are too long to save (at most 8 KB)",
        ));
    }
    Ok(encoded)
}
fn row(r: &Row) -> rusqlite::Result<Value> {
    Ok(
        json!({"id":r.get::<_,i64>("id")?,"projectId":r.get::<_,String>("project_id")?,
        "page":r.get::<_,String>("page")?,"name":r.get::<_,String>("name")?,"query":r.get::<_,String>("query")?,
        "createdBy":r.get::<_,Option<i64>>("created_by")?,
        "createdAt":display_date(r.get("created_at")?),"updatedAt":display_date(r.get("updated_at")?)}),
    )
}
/// Matches the names equal to `name` under Unicode simple case folding, as Go's strings.EqualFold.
pub fn folded(name: &str) -> regex::Regex {
    let pattern = format!(r"\A(?i:{})\z", regex::escape(name));
    regex::Regex::new(&pattern).expect("an escaped name")
}
pub fn handle(app: &App, c: &Call, p: &account::Project, user: i64) -> Result {
    let mut db = app.serve(c)?;
    let tx = db.transaction()?;
    if c.method == "GET" {
        let target = get(&c.query, "page");
        if !page(target) {
            return Err(err(400, "page must be logs or spans"));
        }
        let _failing = monitoring::error_context("failed to list saved filters");
        let rows=tx.prepare("SELECT f.*,u.name AS creator FROM saved_filters f LEFT JOIN users u ON u.id=f.created_by WHERE project_id=? AND page=? ORDER BY f.name,f.id")?.query_map([&p.id,target],|r|{
            let mut item=row(r)?;
            item["createdByName"]=json!(r.get::<_,Option<String>>("creator")?);
            Ok(item)
        })?.collect::<rusqlite::Result<Vec<_>>>()?;
        return Ok(json!({"data":rows}));
    }
    if p.readonly {
        return Err(err(403, "Access denied"));
    }
    #[derive(Deserialize, Default)]
    #[serde(default)]
    struct Input {
        page: String,
        name: Option<String>,
        query: Option<String>,
    }
    let create = c.method == "POST";
    let mut id = 0;
    let mut old = Value::Null;
    let select = "SELECT * FROM saved_filters WHERE project_id=? AND id=?";
    if !create {
        id = c.path[14..]
            .parse::<i64>()
            .map_err(|_| err(400, "Invalid saved filter id"))?;
    }
    let req = match c.method.as_str() {
        "DELETE" => Input::default(),
        _ => parse::<Input>(&c.body)?,
    };
    if !create {
        old = tx
            .query_row(select, params![p.id, id], row)
            .optional()?
            .ok_or(err(404, "Saved filter not found"))?;
        if c.method == "DELETE" {
            tx.execute(
                "DELETE FROM saved_filters WHERE project_id=? AND id=?",
                params![p.id, id],
            )?;
            tx.commit()?;
            return Ok(json!({}));
        }
    }
    let target = old["page"].as_str().unwrap_or(&req.page);
    if !page(target) {
        return Err(validation("page must be logs or spans"));
    }
    let name = req
        .name
        .as_deref()
        .or(old["name"].as_str())
        .unwrap_or_default()
        .trim();
    if name.is_empty() {
        return Err(validation("Name is required"));
    }
    if name.chars().count() > 100 {
        return Err(validation("Name must be at most 100 characters"));
    }
    let canonical = match &req.query {
        None if !create => old["query"].as_str().unwrap_or_default().to_owned(),
        text => query(target, text.as_deref().unwrap_or_default())?,
    };
    let others = tx
        .prepare("SELECT name FROM saved_filters WHERE project_id=? AND page=? AND id<>?")?
        .query_map(params![p.id, target, id], |r| r.get::<_, String>(0))?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    if create && others.len() >= 100 {
        return Err(validation(
            "A project can have at most 100 saved filters per page",
        ));
    }
    let same = folded(name);
    if req.name.is_some() && others.iter().any(|n| same.is_match(n)) {
        return Err(validation("A saved filter with this name already exists"));
    }
    if create {
        let t = now();
        tx.execute("INSERT INTO saved_filters(project_id,page,name,query,created_by,created_at,updated_at) VALUES (?,?,?,?,?,?,?)",params![p.id,target,name,canonical,user,t,t])?;
        id = tx.last_insert_rowid()
    } else {
        tx.execute(
            "UPDATE saved_filters SET name=?,query=?,updated_at=? WHERE project_id=? AND id=?",
            params![name, canonical, now(), p.id, id],
        )?;
    }
    let result = tx.query_row(select, params![p.id, id], row)?;
    tx.commit()?;
    Ok(result)
}
