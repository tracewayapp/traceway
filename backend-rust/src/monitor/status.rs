use super::*;

pub fn route(c: &Call) -> bool {
    matches!(
        c.path.split('/').collect::<Vec<_>>().as_slice(),
        ["organizations", _, "status-pages" | "incidents", ..]
            | [
                "organizations",
                _,
                "overview",
                "incidents" | "counts" | "monitors"
            ]
    )
}
pub fn read(c: &Call) -> bool {
    matches!(
        (
            c.method.as_str(),
            c.path.split('/').collect::<Vec<_>>().as_slice()
        ),
        (
            "GET",
            ["organizations", _, "status-pages" | "incidents"]
                | ["organizations", _, "incidents", _, "updates"]
                | ["organizations", _, "status-pages", _, "incidents"]
                | ["organizations", _, "overview", "counts" | "monitors"]
        ) | ("POST", ["organizations", _, "overview", "incidents"])
    )
}
fn id(s: &str) -> Result<i64> {
    s.parse().ok().filter(|n| *n > 0).ok_or_else(invalid)
}
fn page(r: &Row) -> rusqlite::Result<Value> {
    let s = |k: &str| r.get::<_, String>(k);
    Ok(
        json!({"id":r.get::<_,i64>("id")?,"organizationId":r.get::<_,i64>("organization_id")?,"slug":s("slug")?,
 "name":s("name")?,"isPublic":r.get::<_,bool>("is_public")?,"checkIds":r.get::<_, crate::go_json::Column>("check_ids").map(|c| c.0)?,
 "description":s("description")?,"logoKey":s("logo_key")?,"customDomain":s("custom_domain")?,
 "createdAt":display_date(s("created_at")?),"updatedAt":display_date(s("updated_at")?)}),
    )
}
fn lookup(db: &Connection, org: i64, key: i64) -> Result {
    db.query_row(
        "SELECT * FROM status_pages WHERE organization_id=? AND id=?",
        [org, key],
        page,
    )
    .optional()?
    .ok_or_else(|| err(404, "Status page not found"))
}
#[derive(Deserialize, Default)]
#[serde(default, rename_all = "camelCase")]
struct Page {
    name: Option<String>,
    slug: Option<String>,
    is_public: Option<bool>,
    check_ids: Option<Vec<Option<i64>>>,
    description: Option<String>,
    custom_domain: Option<String>,
    expected_updated_at: Option<String>,
}
fn body(data: &[u8]) -> Result<Page> {
    match parse(data)? {
        Value::Null => Ok(Page::default()),
        v @ Value::Object(_) => serde_json::from_value(v).map_err(|_| invalid()),
        _ => Err(invalid()),
    }
}
fn micros(t: DateTime<Utc>) -> DateTime<Utc> {
    DateTime::from_timestamp_micros(t.timestamp_micros()).unwrap_or(t)
}
fn revision(previous: &Value) -> Result<String> {
    let now = micros(Utc::now());
    let previous = date(previous["updatedAt"].as_str().unwrap_or_default())?;
    Ok(stamp(if now <= previous {
        micros(previous) + chrono::Duration::microseconds(1)
    } else {
        now
    }))
}
fn expect(req: &Page, previous: &Value, agent: bool) -> Result<()> {
    let expected = req.expected_updated_at.as_deref().unwrap_or_default();
    if expected.is_empty() {
        return if agent {
            Err(validation(
                "expectedUpdatedAt is required for agent updates. Use updatedAt from the status page list.",
            ))
        } else {
            Ok(())
        };
    }
    let expected = DateTime::parse_from_rfc3339(expected)
        .ok()
        .filter(|_| expected.as_bytes()[10] == b'T' && !expected.ends_with('z'))
        .ok_or_else(|| validation("expectedUpdatedAt must be an RFC3339 timestamp."))?;
    if date(previous["updatedAt"].as_str().unwrap_or_default())? != expected {
        return Err(err(
            409,
            "Status page changed since it was read. List status pages again and review the changes before saving.",
        ));
    }
    Ok(())
}
fn save(
    db: &Connection,
    org: i64,
    c: &Call,
    req: Page,
    previous: Option<&Value>,
    base: &str,
) -> Result {
    let name = req.name.as_deref().unwrap_or_default().trim();
    let slug = req
        .slug
        .as_deref()
        .unwrap_or_default()
        .trim()
        .to_lowercase();
    let public = req.is_public == Some(true);
    let domain = req
        .custom_domain
        .as_deref()
        .unwrap_or_default()
        .trim()
        .to_lowercase();
    let desc = req.description.as_deref().unwrap_or_default().trim();
    let ids: Vec<i64> = req
        .check_ids
        .iter()
        .flatten()
        .map(|n| n.unwrap_or_default())
        .collect();
    let key = previous.map_or(0, |p| p["id"].as_i64().unwrap_or_default());
    if name.is_empty() {
        return Err(validation("Name is required."));
    }
    if name.len() > 200 {
        return Err(validation("Name must be 200 characters or fewer."));
    }
    if !regex::Regex::new("^[a-z0-9][a-z0-9-]{1,58}[a-z0-9]$")
        .unwrap()
        .is_match(&slug)
    {
        return Err(validation(
            "Slug must be 3-60 characters of lowercase letters, digits, and hyphens.",
        ));
    }
    if ids.is_empty() {
        return Err(validation("Select at least one check."));
    }
    if ids.len() > 50 {
        return Err(validation("A status page can show at most 50 checks."));
    }
    if desc.len() > 500 {
        return Err(validation("Description must be 500 characters or fewer."));
    }
    if !domain.is_empty() {
        if !regex::Regex::new(
            r"^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)+$",
        )
        .unwrap()
        .is_match(&domain)
        {
            return Err(validation(
                "Custom domain must be a bare hostname like status.example.com (no scheme or path).",
            ));
        }
        if url::Url::parse(base)
            .ok()
            .is_some_and(|u| u.host_str() == Some(domain.as_str()))
            || domain.eq_ignore_ascii_case(c.host.split(':').next().unwrap_or_default())
        {
            return Err(validation(
                "Custom domain must not be the host Traceway itself is served on.",
            ));
        }
    }
    for n in &ids {
        if !db.prepare("SELECT 1 FROM synthetic_checks c JOIN projects p ON p.id=c.project_id WHERE p.organization_id=? AND c.id=?")?.exists([org,*n])?{return Err(validation("One of the selected checks does not belong to this organization."))}
    }
    if db
        .prepare("SELECT 1 FROM status_pages WHERE slug=? AND id<>?")?
        .exists(params![slug, key])?
    {
        return Err(validation("This slug is already taken."));
    }
    if !domain.is_empty()
        && db
            .prepare("SELECT 1 FROM status_pages WHERE custom_domain=? AND id<>?")?
            .exists(params![domain, key])?
    {
        return Err(validation(
            "This custom domain is already used by another status page.",
        ));
    }
    let ids = json!(ids);
    let key = match previous {
        None => {
            let t = stamp(micros(Utc::now()));
            db.query_row("INSERT INTO status_pages(organization_id,slug,name,is_public,check_ids,description,custom_domain,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?) RETURNING id",params![org,slug,name,public,ids,desc,domain,t,t],|r|r.get::<_,i64>(0))?
        }
        Some(previous) => {
            db.execute("UPDATE status_pages SET slug=?,name=?,is_public=?,check_ids=?,description=?,custom_domain=?,updated_at=? WHERE organization_id=? AND id=?",params![slug,name,public,ids,desc,domain,revision(previous)?,org,key])?;
            key
        }
    };
    lookup(db, org, key)
}
fn image(bytes: &[u8]) -> Result<&'static str> {
    if bytes.starts_with(b"\x89PNG\r\n\x1a\n") {
        Ok("image/png")
    } else if bytes.starts_with(&[255, 216, 255]) {
        Ok("image/jpeg")
    } else {
        Err(validation("The logo must be a PNG or JPEG image."))
    }
}
fn path(key: i64) -> String {
    format!("statuspages/{key}/logo")
}
fn logo(db: &Connection, org: i64, previous: &Value) -> Result {
    let key = previous["id"].as_i64().unwrap_or_default();
    db.execute(
        "UPDATE status_pages SET logo_key=?,updated_at=? WHERE organization_id=? AND id=?",
        params![path(key), revision(previous)?, org, key],
    )?;
    lookup(db, org, key)
}
fn incident(r: &Row) -> rusqlite::Result<Value> {
    let n = |k: &str| r.get::<_, Option<i64>>(k);
    Ok(
        json!({"id":n("id")?,"checkId":n("check_id")?,"projectId":r.get::<_,Option<String>>("project_id")?,
 "statusPageId":n("status_page_id")?,"title":r.get::<_,String>("title")?,"startedAt":display_date(r.get("started_at")?),
 "resolvedAt":r.get::<_,Option<String>>("resolved_at")?.map(display_date),"errorMessage":r.get::<_,String>("error_message")?}),
    )
}
const JOIN: &str = "FROM check_incidents i LEFT JOIN synthetic_checks c ON c.id=i.check_id LEFT JOIN projects p ON p.id=c.project_id LEFT JOIN status_pages s ON s.id=i.status_page_id WHERE coalesce(s.organization_id,p.organization_id)=?";
fn load(db: &Connection, org: i64, key: i64) -> Result {
    db.query_row(
        &format!("SELECT i.* {JOIN} AND i.id=?"),
        [org, key],
        incident,
    )
    .optional()?
    .ok_or_else(|| err(404, "Incident not found"))
}
fn history(db: &Connection, org: i64, pg: Option<&Value>, days: bool) -> Result<Vec<Value>> {
    let sql = format!(
        "SELECT i.id,i.check_id,i.project_id,i.status_page_id,i.title,i.started_at,i.resolved_at,i.error_message,c.name,s.name,(SELECT count(*) FROM incident_updates u WHERE u.incident_id=i.id),(SELECT m.id FROM post_mortems m WHERE m.incident_id=i.id) {JOIN} AND (i.started_at>=? OR i.resolved_at IS NULL OR i.resolved_at>=?) ORDER BY i.started_at DESC,i.id DESC"
    );
    let start = if days {
        stamp(Utc::now() - chrono::Duration::days(90))
    } else {
        "0001-01-01T00:00:00Z".into()
    };
    let mut stmt = db.prepare(&sql)?;
    let mut rows = stmt.query(params![org, start, start])?;
    let mut list = vec![];
    while let Some(r) = rows.next()? {
        let mut entry = incident(r)?;
        if let Some(pg) = pg
            && entry["statusPageId"] != pg["id"]
            && !pg["checkIds"]
                .as_array()
                .is_some_and(|a| a.contains(&entry["checkId"]))
        {
            continue;
        }
        let s = |k: usize| r.get::<_, Option<String>>(k);
        entry["checkName"] = json!(s(8)?);
        entry["statusPageName"] = json!(s(9)?);
        entry["updatesCount"] = json!(r.get::<_, i64>(10)?);
        entry["postMortemId"] = json!(r.get::<_, Option<i64>>(11)?);
        list.push(entry);
    }
    Ok(list)
}
fn update(r: &Row) -> rusqlite::Result<Value> {
    Ok(
        json!({"id":r.get::<_,i64>("id")?,"incidentId":r.get::<_,i64>("incident_id")?,"status":r.get::<_,String>("status")?,"message":r.get::<_,String>("message")?,"createdBy":r.get::<_,Option<i64>>("created_by")?,"createdAt":display_date(r.get("created_at")?)}),
    )
}
fn timeline(db: &Connection, key: i64) -> Result<Vec<Value>> {
    Ok(db
        .prepare(
            "SELECT * FROM incident_updates WHERE incident_id=? ORDER BY created_at DESC,id DESC",
        )?
        .query_map([key], update)?
        .collect::<rusqlite::Result<_>>()?)
}
use gobind::Go::Text;
const MANUAL: gobind::Fields = &[
    ("title", Text),
    ("startedAt", Text),
    ("resolvedAt", Text),
    ("message", Text),
];
const EDIT: gobind::Fields = &[("title", Text), ("startedAt", Text), ("resolvedAt", Text)];
const UPDATE: gobind::Fields = &[("status", Text), ("message", Text)];
/// The body once Go's binder accepts it into its request struct, as read before any lookup.
fn bound(body: &[u8], name: &str, fields: gobind::Fields) -> Result {
    gobind::bind(body, name, fields).map_err(|_| invalid())?;
    parse(body)
}
fn post(db: &Connection, key: i64, user: i64, req: &Value, status: &str, t: &str) -> Result {
    if !matches!(
        status,
        "investigating" | "identified" | "monitoring" | "update" | "resolved"
    ) {
        return Err(validation(
            "Status must be one of investigating, identified, monitoring, update, resolved.",
        ));
    }
    let msg = text(req, "message").trim();
    if msg.chars().count() > 2000 {
        return Err(validation("Message must be 2000 characters or fewer."));
    }
    Ok(db.query_row("INSERT INTO incident_updates(incident_id,status,message,created_by,created_at) VALUES(?,?,?,?,?) RETURNING *",params![key,status,msg,user,t],update)?)
}
fn edit(db: &Connection, org: i64, user: i64, req: &Value, old: &Value, page_id: i64) -> Result {
    let title = text(req, "title").trim();
    let manual = page_id > 0 || !old["statusPageId"].is_null();
    if manual && title.is_empty() {
        return Err(validation("Title is required."));
    }
    if title.chars().count() > 200 {
        return Err(validation("Title must be 200 characters or fewer."));
    }
    if !manual && (!req["startedAt"].is_null() || !req["resolvedAt"].is_null()) {
        return Err(validation(
            "Start and resolve times of auto-detected incidents are managed by the monitor.",
        ));
    }
    let start = match req["startedAt"]
        .as_str()
        .filter(|s| !s.is_empty())
        .or(old["startedAt"].as_str())
    {
        Some(s) => date(s).map_err(|_| validation("Started at must be an RFC 3339 timestamp."))?,
        None => Utc::now(),
    };
    let end = req["resolvedAt"]
        .as_str()
        .or(old["resolvedAt"].as_str())
        .filter(|s| !s.is_empty())
        .map(date)
        .transpose()
        .map_err(|_| validation("Resolved at must be an RFC 3339 timestamp."))?;
    if end.is_some_and(|t| t < start) {
        return Err(validation("Resolved at must not be before started at."));
    }
    let key = if page_id > 0 {
        let key=db.query_row("INSERT INTO check_incidents(status_page_id,title,started_at,resolved_at) VALUES(?,?,?,?) RETURNING id",params![page_id,title,stamp(start),end.map(stamp)],|r|r.get::<_,i64>(0))?;
        post(
            db,
            key,
            user,
            req,
            if end.is_some() {
                "resolved"
            } else {
                "investigating"
            },
            &stamp(end.unwrap_or(start)),
        )?;
        key
    } else {
        let key = number(old, "id");
        if manual {
            db.execute(
                "UPDATE check_incidents SET title=?,started_at=?,resolved_at=? WHERE id=?",
                params![title, stamp(start), end.map(stamp), key],
            )?;
            if !old["resolvedAt"].is_null() && end.is_none() {
                post(db, key, user, &json!({}), "investigating", &now())?;
            }
        } else {
            db.execute(
                "UPDATE check_incidents SET title=? WHERE id=?",
                params![title, key],
            )?;
        }
        key
    };
    load(db, org, key)
}
fn listing(db: &Connection, org: i64, c: &Call, pg: Option<&Value>) -> Result {
    let mut list = history(db, org, pg, false)?;
    let pagination = if pg.is_some() {
        let at = |k: &str, fallback: &str| {
            c.query
                .get(k)
                .map_or(fallback, String::as_str)
                .parse::<i64>()
                .unwrap_or(0)
        };
        let page_size = match at("pageSize", "25") {
            ..1 => 25,
            101.. => 100,
            n => n as usize,
        };
        groups::Page {
            page: at("page", "1").max(1) as usize,
            page_size,
        }
    } else {
        let req: Value = parse(&c.body)?;
        let search = text(&req, "search").to_lowercase();
        let (from, to) = range(&req, true)?;
        list.retain(|i| {
            text(i, "startedAt") <= to.as_str()
                && (i["resolvedAt"].is_null() || text(i, "resolvedAt") >= from.as_str())
                && ["title", "checkName", "errorMessage", "statusPageName"]
                    .iter()
                    .any(|k| text(i, k).to_lowercase().contains(&search))
        });
        serde_json::from_value(req["pagination"].clone()).unwrap_or(groups::Page {
            page: 1,
            page_size: 25,
        })
    };
    let offset = pagination.offset()?;
    let mut result = json!({"data":list.iter().skip(offset).take(pagination.page_size).collect::<Vec<_>>(),"pagination":pagination.response(list.len())});
    if let Some(pg) = pg {
        result["statusPage"] = json!({"id":pg["id"],"name":pg["name"]})
    }
    Ok(result)
}
fn manage(
    db: &Connection,
    org: i64,
    user: &auth::Identity,
    c: &Call,
    base: &str,
    parts: &[&str],
) -> Result {
    let agent = user.kind != "session";
    let user = user.id;
    match (c.method.as_str(), parts) {
        ("GET", ["status-pages"]) => {
            let pages = db
                .prepare("SELECT * FROM status_pages WHERE organization_id=? ORDER BY name,id")?
                .query_map([org], page)?
                .collect::<rusqlite::Result<Vec<_>>>()?;
            Ok(json!({"statusPages":pages}))
        }
        ("POST", ["status-pages"]) => save(db, org, c, body(&c.body)?, None, base),
        (m, ["status-pages", key, rest @ ..]) => {
            let key = id(key).map_err(|_| err(400, "Invalid status page id"))?;
            let req = match (m, rest) {
                ("PUT", []) => Some(body(&c.body)?),
                _ => None,
            };
            let opened: Value = match (m, rest) {
                ("POST", ["incidents"]) => bound(&c.body, "manualIncidentRequest", MANUAL)?,
                _ => Value::Null,
            };
            #[cfg(feature = "pgch")]
            if matches!((m, rest), ("PUT" | "DELETE", []) | ("POST", ["logo"])) {
                db.prepare(
                    "SELECT id FROM status_pages WHERE organization_id=? AND id=? FOR NO KEY UPDATE",
                )?
                .exists([org, key])?;
            }
            let pg = lookup(db, org, key)?;
            match (m, rest) {
                ("PUT", []) => {
                    let req = req.unwrap_or_default();
                    expect(&req, &pg, agent)?;
                    save(db, org, c, req, Some(&pg), base)
                }
                ("DELETE", []) => {
                    db.execute(
                        "DELETE FROM status_pages WHERE id=? AND organization_id=?",
                        [key, org],
                    )?;
                    Ok(json!({"deleted":true}))
                }
                ("POST", ["logo"]) => logo(db, org, &pg),
                ("GET", ["incidents"]) => listing(db, org, c, Some(&pg)),
                ("POST", ["incidents"]) => edit(db, org, user, &opened, &Value::Null, key),
                _ => Err(err(404, "Not found")),
            }
        }
        ("GET", ["incidents"]) => Ok(json!({"incidents":history(db,org,None,true)?})),
        ("POST", ["overview", "incidents"]) => listing(db, org, c, None),
        ("GET", ["overview", "counts"]) => {
            let down=db.query_row("SELECT count(*) FROM synthetic_checks c JOIN projects p ON p.id=c.project_id WHERE p.organization_id=? AND c.enabled=true AND c.current_status='down'",[org],|r|r.get::<_,i64>(0))?;
            let open = db.query_row(
                "SELECT count(*) FROM pages WHERE organization_id=? AND status='open'",
                [org],
                |r| r.get::<_, i64>(0),
            )?;
            Ok(json!({"downMonitorsCount":down,"openPagesCount":open}))
        }
        (m, ["incidents", key, rest @ ..]) => {
            let req: Value = match (m, rest) {
                ("PUT", []) => bound(&c.body, "editIncidentRequest", EDIT)?,
                ("POST", ["updates"]) => bound(&c.body, "postIncidentUpdateRequest", UPDATE)?,
                _ => Value::Null,
            };
            let update = match (m, rest) {
                ("DELETE", ["updates", update]) => {
                    id(update).map_err(|_| err(400, "Invalid update id"))?
                }
                _ => 0,
            };
            let key = id(key).map_err(|_| err(400, "Invalid incident id"))?;
            let old = load(db, org, key)?;
            let manual = !old["statusPageId"].is_null();
            match (m, rest) {
                ("PUT", []) => edit(db, org, user, &req, &old, 0),
                ("DELETE", []) => {
                    if !manual {
                        return Err(validation(
                            "Only manually recorded incidents can be deleted.",
                        ));
                    }
                    db.execute("DELETE FROM check_incidents WHERE id=?", [key])?;
                    Ok(json!({"deleted":true}))
                }
                ("GET", ["updates"]) => Ok(json!({"incident":old,"updates":timeline(db,key)?})),
                ("POST", ["updates"]) => {
                    let status = text(&req, "status");
                    let t = now();
                    if status == "resolved" {
                        if !manual && old["resolvedAt"].is_null() {
                            return Err(validation(
                                "Auto-detected incidents resolve when the monitor recovers.",
                            ));
                        }
                        db.execute("UPDATE check_incidents SET resolved_at=? WHERE id=? AND resolved_at IS NULL",params![t,key])?;
                    }
                    post(db, key, user, &req, status, &t)
                }
                ("DELETE", ["updates", _]) => {
                    if db.execute(
                        "DELETE FROM incident_updates WHERE id=? AND incident_id=?",
                        [update, key],
                    )? == 0
                    {
                        return Err(err(404, "Incident update not found"));
                    }
                    Ok(json!({"deleted":true}))
                }
                _ => Err(err(404, "Not found")),
            }
        }
        _ => Err(err(404, "Not found")),
    }
}
pub fn handle(app: &App, c: &Call, user: &auth::Identity) -> Result<Response> {
    let path = c.path.split('/').collect::<Vec<_>>();
    let org = id(path[1])?;
    let parts = &path[2..];
    let mut db = app.serve(c)?;
    let mut tx = db.transaction()?;
    let role = members::role(&tx, org, user.id)?.ok_or(err(403, "Access denied"))?;
    if !read(c) && !matches!(role.as_str(), "admin" | "owner") {
        return Err(err(403, "Access denied"));
    }
    if parts == ["overview", "monitors"] && c.method == "GET" {
        let projects = tx
            .prepare("SELECT id,name FROM projects WHERE organization_id=? ORDER BY name")?
            .query_map([org], |r| {
                Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))
            })?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        let monitored = tx
            .prepare("SELECT DISTINCT c.project_id FROM synthetic_checks c JOIN projects p ON p.id=c.project_id WHERE p.organization_id=?")?
            .query_map([org], |r| r.get::<_, String>(0))?
            .collect::<rusqlite::Result<std::collections::HashSet<_>>>()?;
        tx.commit()?;
        drop(db);
        let mut checks = vec![];
        let mut partial = false;
        let input = json!({"fromDate":Utc::now()-chrono::Duration::days(30)});
        for (p, name) in projects {
            // Go reads the results of the projects that have monitors only.
            if !monitored.contains(&p) {
                continue;
            }
            let aggregated =
                monitoring::spanned(&format!("org overview monitors: project {p}"), &[], || {
                    aggregate_range(app, &input, &p, 0)
                });
            let mut data = aggregated.or_else(|e| {
                monitoring::capture_error(
                    &format!("failed to aggregate check results for project {p}"),
                    &e.1,
                );
                partial = true;
                list(&*app.read()?, CHECKS, &p)
            })?;
            for mut item in data["checks"].take().as_array_mut().unwrap().drain(..) {
                let fields = item.as_object_mut().unwrap();
                let aggregates = fields.shift_remove("aggregates").unwrap_or_default();
                fields.insert("projectName".into(), json!(name));
                fields.insert("aggregates".into(), aggregates);
                checks.push(item);
            }
        }
        return Ok(Json(json!({"checks":checks,"partial":partial})).into_response());
    }
    if let ("POST", ["status-pages", key, "logo"]) = (c.method.as_str(), parts) {
        let key = id(key).map_err(|_| err(400, "Invalid status page id"))?;
        lookup(&tx, org, key)?;
        // Object storage takes its time, and everybody's writes wait for this session.
        drop(tx);
        drop(db);
        if c.body.len() > 1 << 20 {
            return Err(validation("The logo must be 1MB or smaller."));
        }
        image(&c.body)?;
        storage::write(self::path(key), &c.body).map_err(internal)?;
        db = app.serve(c)?;
        tx = db.transaction()?;
    }
    let response = manage(&tx, org, user, c, &app.url, parts)?;
    tx.commit()?;
    let created = c.method == "POST"
        && matches!(
            parts,
            ["status-pages"] | ["status-pages", _, "incidents"] | ["incidents", _, "updates"]
        );
    Ok((
        if created {
            StatusCode::CREATED
        } else {
            StatusCode::OK
        },
        Json(response),
    )
        .into_response())
}
pub fn public(app: &App, c: &Call) -> Result<Response> {
    let parts = c.path.split('/').collect::<Vec<_>>();
    let (slug, logo) = match parts.as_slice() {
        ["status", slug] => (slug.to_lowercase(), false),
        ["status", slug, "logo"] => (slug.to_lowercase(), true),
        _ => return Err(err(404, "Status page not found")),
    };
    let missing = if logo {
        "Not found"
    } else {
        "Status page not found"
    };
    let db = app.read()?;
    let page = db
        .query_row(
            "SELECT * FROM status_pages WHERE slug=? AND is_public=true",
            [&slug],
            page,
        )
        .optional()?
        .ok_or_else(|| err(404, missing))?;
    let has_logo = !text(&page, "logoKey").is_empty();
    if logo {
        if !has_logo {
            return Err(err(404, missing));
        }
        drop(db);
        let data = storage::read(path(number(&page, "id"))).map_err(|_| err(404, missing))?;
        return Ok((
            [
                ("content-type", image(&data)?),
                ("cache-control", "public, max-age=300"),
            ],
            data,
        )
            .into_response());
    }
    let org = number(&page, "organizationId");
    let history = history(&db, org, Some(&page), true)?;
    let mut past = vec![];
    for item in history.iter().take(30) {
        let mut updates = timeline(&db, number(item, "id"))?;
        for u in &mut updates {
            u.as_object_mut()
                .unwrap()
                .retain(|k, _| matches!(k.as_str(), "status" | "message" | "createdAt"))
        }
        let mut title = text(item, "title").to_string();
        if title.is_empty() {
            title = format!("{} is down", text(item, "checkName"))
        }
        past.push(json!({"title":title,"startedAt":item["startedAt"],"resolvedAt":item["resolvedAt"],"updates":updates}));
    }
    let mut checks = vec![];
    for key in page["checkIds"]
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(Value::as_i64)
    {
        if let Some(check)=db.query_row("SELECT c.* FROM synthetic_checks c JOIN projects p ON p.id=c.project_id WHERE p.organization_id=? AND c.id=?",[org,key],|r|row(r,CHECKS)).optional()?{checks.push(check)}
    }
    drop(db);
    let time = Utc::now();
    let input =
        json!({"fromDate":time-chrono::Duration::days(90),"toDate":time,"intervalMinutes":1440});
    for check in &mut checks {
        let key = number(check, "id");
        let mut days =
            aggregate_range(app, &input, text(check, "projectId"), key)?["series"].take();
        let (mut measured, mut up) = (0, 0);
        for day in days.as_array_mut().unwrap() {
            measured += number(day, "total") - number(day, "missed");
            up += number(day, "up");
            day["avgLatencyMs"] = json!(0);
            day["maxLatencyMs"] = json!(0);
        }
        let incidents = history
            .iter()
            .filter(|i| i["checkId"] == key)
            .take(20)
            .map(|i| json!({"startedAt":i["startedAt"],"resolvedAt":i["resolvedAt"]}))
            .collect::<Vec<_>>();
        let status = if check["enabled"] == true {
            text(check, "currentStatus")
        } else {
            "unknown"
        };
        *check = json!({"name":check["name"],"checkType":check["checkType"],"status":status,"uptimePct":(measured>0).then(||100.*up as f64/measured as f64),"days":days,"incidents":incidents})
    }
    Ok(Json(json!({"name":page["name"],"description":page["description"],"hasLogo":has_logo,"checks":checks,"pastIncidents":past,"generatedAt":time})).into_response())
}
