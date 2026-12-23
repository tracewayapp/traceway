use super::*;
use account::Project;

pub fn agent(c: &Call) -> Option<(&'static str, bool)> {
    let path = c.path.split('/').collect::<Vec<_>>();
    match (c.method.as_str(), path.as_slice()) {
        ("POST", ["post-mortems"]) => Some(("post-mortems", true)),
        ("PUT", ["post-mortems", _]) => Some(("post-mortems/:id", true)),
        ("POST", ["dashboards", _, "embed-token"]) => Some(("", false)),
        ("POST", ["dashboards", "import"]) => Some(("dashboards/import", true)),
        ("GET", ["dashboards" | "dashboard-templates" | "post-mortems"])
        | ("GET", ["dashboards", "library" | "starred"])
        | ("GET", ["post-mortems", _] | ["post-mortems", _, "activity"]) => Some(("", false)),
        ("GET", ["dashboards", id] | ["dashboards", id, "export"]) if id.parse::<i64>().is_ok() => {
            Some(("", false))
        }
        _ => None,
    }
}
pub fn handle(app: &App, c: &Call, p: &Project, user: &auth::Identity) -> Result {
    let mut db = app.serve(c)?;
    let tx = db.transaction()?;
    let parts = c.path.split('/').collect::<Vec<_>>();
    let output = if parts[0] == "post-mortems" {
        post_mortem(&tx, c, p, user.id, &parts[1..])?
    } else {
        dashboards::handle(&tx, c, Some(p), user, &parts)?
    };
    tx.commit()?;
    Ok(output)
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Edit {
    title: String,
    content_md: String,
    tags: Option<Vec<String>>,
    incident_id: Option<i64>,
    expected_updated_at: Option<DateTime<Utc>>,
}
/// The body once Go's binder accepts it into postMortemRequest, whose times it reads strictly.
fn edit(body: &[u8]) -> Result<Edit> {
    use gobind::Go::{Int, Text, Texts, Time};
    let fields = &[
        ("title", Text),
        ("contentMd", Text),
        ("tags", Texts),
        ("incidentId", Int),
        ("expectedUpdatedAt", Time),
    ];
    gobind::bind(body, "postMortemRequest", fields).map_err(|_| invalid())?;
    parse(body)
}
/// The list leaves the documents' text in the database, which filters, counts and pages.
fn post_mortems(db: &Connection, c: &Call, p: &Project) -> Result {
    let page = groups::Page::from_query(&c.query);
    let like = |s: &str| {
        s.replace('\\', "\\\\")
            .replace('%', "\\%")
            .replace('_', "\\_")
    };
    let mut args = vec![p.id.clone()];
    let mut filter = String::from("m.project_id=?1");
    let search = get(&c.query, "search").trim().to_lowercase();
    if !search.is_empty() {
        args.push(format!("%{}%", like(&search)));
        filter += r" AND (lower(m.title) LIKE ?2 ESCAPE '\' OR lower(m.content_md) LIKE ?2 ESCAPE '\' OR lower(m.tags) LIKE ?2 ESCAPE '\')";
    }
    for tag in &c.tags {
        let tag = tag.trim().to_lowercase();
        if !tag.is_empty() {
            args.push(format!("%\"{}\"%", like(&tag)));
            filter += &format!(r" AND m.tags LIKE ?{} ESCAPE '\'", args.len());
        }
    }
    let args: Vec<&dyn rusqlite::ToSql> = args.iter().map(|a| a as _).collect();
    let rows = db.prepare(&format!("SELECT m.id,m.title,m.tags,m.incident_id,m.created_by,m.updated_by,m.created_at,m.updated_at,u.name,v.name
        FROM post_mortems m LEFT JOIN users u ON m.created_by=u.id LEFT JOIN users v ON m.updated_by=v.id
        WHERE {filter} ORDER BY m.updated_at DESC,m.id DESC LIMIT {} OFFSET {}", page.page_size, page.go_offset()))?.query_map(args.as_slice(),|r|{
        let tags:Vec<String>=crate::go_json::from_str(&r.get::<_,String>(2)?).unwrap_or_default();
        Ok(json!({"id":r.get::<_,i64>(0)?,"organizationId":p.org,"projectId":p.id,"incidentId":r.get::<_,Option<i64>>(3)?,"title":r.get::<_,String>(1)?,"tags":tags,"createdBy":r.get::<_,Option<i64>>(4)?,"updatedBy":r.get::<_,Option<i64>>(5)?,"createdAt":display_date(r.get(6)?),"updatedAt":display_date(r.get(7)?),"createdByName":r.get::<_,Option<String>>(8)?,"updatedByName":r.get::<_,Option<String>>(9)?}))
    })?.collect::<rusqlite::Result<Vec<_>>>()?;
    let total: i64 = db.query_row(
        &format!("SELECT count(*) FROM post_mortems m WHERE {filter}"),
        args.as_slice(),
        |r| r.get(0),
    )?;
    Ok(json!({"data":rows,"pagination":page.response(total as usize)}))
}
fn post_mortem(db: &Connection, c: &Call, p: &Project, user: i64, parts: &[&str]) -> Result {
    let method = c.method.as_str();
    if method != "GET" && p.readonly {
        return Err(err(403, "Access denied"));
    }
    let id = parts
        .first()
        .map(|s| {
            s.parse::<i64>()
                .ok()
                .filter(|i| *i > 0)
                .ok_or_else(|| err(400, "Invalid post-mortem id"))
        })
        .transpose()?;
    let sent: Option<Edit> = match (method, parts) {
        ("PUT", [_]) => Some(edit(&c.body)?),
        _ => None,
    };
    if method == "PUT"
        && let Some(i) = id
    {
        db.execute(
            "UPDATE post_mortems SET id=id WHERE id=? AND project_id=?",
            params![i, p.id],
        )?;
    }
    let missing = || err(404, "Post-mortem not found");
    let load = |id: i64| -> Result<Option<Value>> {
        let sql = "SELECT m.id,m.title,m.content_md,m.tags,m.incident_id,m.created_by,m.updated_by,m.created_at,m.updated_at,u.name,v.name
        FROM post_mortems m LEFT JOIN users u ON m.created_by=u.id LEFT JOIN users v ON m.updated_by=v.id WHERE m.project_id=? AND m.id=?";
        Ok(db.query_row(sql,params![p.id,id],|r|{
            let tags:Vec<String>=crate::go_json::from_str(&r.get::<_,String>(3)?).unwrap_or_default();
            Ok(json!({"id":r.get::<_,i64>(0)?,"organizationId":p.org,"projectId":p.id,"incidentId":r.get::<_,Option<i64>>(4)?,"title":r.get::<_,String>(1)?,"contentMd":r.get::<_,String>(2)?,"tags":tags,"createdBy":r.get::<_,Option<i64>>(5)?,"updatedBy":r.get::<_,Option<i64>>(6)?,"createdAt":display_date(r.get(7)?),"updatedAt":display_date(r.get(8)?),"createdByName":r.get::<_,Option<String>>(9)?,"updatedByName":r.get::<_,Option<String>>(10)?}))
        }).optional()?)
    };
    if method == "GET" && id.is_none() {
        return post_mortems(db, c, p);
    }
    if let (Some(i), "GET", [_, "activity"]) = (id, method, parts) {
        let events=db.prepare("SELECT e.id,e.user_id,e.action,e.changes,e.created_at,u.name FROM post_mortem_events e JOIN post_mortems m ON m.id=e.post_mortem_id LEFT JOIN users u ON u.id=e.user_id WHERE e.post_mortem_id=? AND m.project_id=? ORDER BY e.created_at DESC,e.id DESC LIMIT 200")?.query_map(params![i,p.id],|r|{
            let changes:Vec<String>=crate::go_json::from_str(&r.get::<_,String>(3)?).unwrap_or_default();
            Ok(json!({"id":r.get::<_,i64>(0)?,"postMortemId":i,"userId":r.get::<_,Option<i64>>(1)?,"action":r.get::<_,String>(2)?,"changes":changes,"createdAt":display_date(r.get(4)?),"userName":r.get::<_,Option<String>>(5)?}))
        })?.collect::<rusqlite::Result<Vec<_>>>()?;
        return Ok(json!({"events":events}));
    }
    let mut previous = Value::Null;
    if let Some(i) = id {
        previous = load(i)?.ok_or_else(missing)?;
        match (method, parts) {
            ("GET", [_]) => return Ok(previous),
            ("DELETE", [_]) => {
                db.execute(
                    "DELETE FROM post_mortems WHERE project_id=? AND id=?",
                    params![p.id, i],
                )?;
                return Ok(json!({"deleted":true}));
            }
            ("PUT", [_]) => {}
            _ => return Err(missing()),
        }
    } else if method != "POST" {
        return Err(missing());
    }
    let edit: Edit = match sent {
        Some(e) => e,
        None => edit(&c.body)?,
    };
    if id.is_some()
        && let Some(expected) = edit.expected_updated_at
        && date(previous["updatedAt"].as_str().ok_or_else(invalid)?)? != expected
    {
        return Err(err(
            409,
            "The post-mortem was changed since it was read. Read it again and reapply the change.",
        ));
    }
    let title = edit.title.trim();
    if title.is_empty() {
        return Err(validation("Title is required."));
    }
    if title.chars().count() > 200 {
        return Err(validation("Title must be 200 characters or fewer."));
    }
    if edit.content_md.len() > 200_000 {
        return Err(validation("Content must be 200KB or smaller."));
    }
    let mut tags = vec![];
    for t in edit.tags.unwrap_or_default() {
        let tag = t.trim().to_lowercase().replace(['"', '\\', ','], "");
        if tag.chars().count() > 50 {
            return Err(validation("Tags must be 50 characters or fewer."));
        }
        if !tag.is_empty() && !tags.contains(&tag) {
            tags.push(tag)
        }
    }
    if tags.len() > 20 {
        return Err(validation("A post-mortem can have at most 20 tags."));
    }
    if let Some(link) = edit.incident_id {
        let owner: Option<Option<String>> = db.query_row("SELECT i.project_id FROM check_incidents i LEFT JOIN synthetic_checks c ON c.id=i.check_id LEFT JOIN projects p ON p.id=c.project_id LEFT JOIN status_pages s ON s.id=i.status_page_id WHERE i.id=? AND (p.organization_id=? OR s.organization_id=?)",params![link,p.org,p.org],|r|r.get(0)).optional()?;
        match owner {
            None => {
                return Err(validation(
                    "The linked incident does not belong to this organization.",
                ));
            }
            Some(Some(project)) if project != p.id => {
                return Err(validation(
                    "The linked incident belongs to a different project.",
                ));
            }
            _ => {}
        }
        if db
            .prepare("SELECT 1 FROM post_mortems WHERE incident_id=? AND id<>?")?
            .exists([link, id.unwrap_or(-1)])?
        {
            return Err(validation("This incident already has a post-mortem."));
        }
    }
    let mut changes = vec![];
    let time = now();
    let tags = json!(tags);
    let (key, action) = if let Some(i) = id {
        for (field, change, value) in [
            ("title", "title", json!(title)),
            ("contentMd", "content", json!(edit.content_md)),
            ("tags", "tags", tags.clone()),
            ("incidentId", "incident link", json!(edit.incident_id)),
        ] {
            if previous[field] != value {
                changes.push(change)
            }
        }
        if changes.is_empty() {
            return Ok(previous);
        }
        db.execute("UPDATE post_mortems SET title=?,content_md=?,tags=?,incident_id=?,updated_by=?,updated_at=? WHERE id=? AND project_id=?",params![title,edit.content_md,tags.to_string(),edit.incident_id,user,time,i,p.id])?;
        (i, "updated")
    } else {
        (db.query_row("INSERT INTO post_mortems(organization_id,project_id,title,content_md,tags,incident_id,created_by,updated_by,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?) RETURNING id",params![p.org,p.id,title,edit.content_md,tags.to_string(),edit.incident_id,user,user,time,time],|r|r.get(0))?,"created")
    };
    db.execute("INSERT INTO post_mortem_events(post_mortem_id,user_id,action,changes,created_at) VALUES(?,?,?,?,?)",params![key,user,action,json!(changes).to_string(),time])?;
    let mut row = load(key)?.ok_or_else(missing)?;
    if id.is_none() {
        for k in ["createdByName", "updatedByName"] {
            row.as_object_mut().unwrap().shift_remove(k);
        }
    }
    Ok(row)
}
