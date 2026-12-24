pub mod embed;
use super::*;
use account::Project;
use serde::Serialize;
use std::collections::HashSet;

mod grafana;
mod widgets;
#[cfg(feature = "pgch")]
use remote::Row;
#[cfg(not(feature = "pgch"))]
use rusqlite::Row;

/// Go decodes a JSON null into a field as its zero value.
fn nullable<'de, D: serde::Deserializer<'de>, T: Default + Deserialize<'de>>(
    d: D,
) -> std::result::Result<T, D::Error> {
    Ok(Option::<T>::deserialize(d)?.unwrap_or_default())
}
#[derive(Clone, Default, Deserialize, Serialize)]
#[serde(default, rename_all = "camelCase")]
struct Widget {
    #[serde(deserialize_with = "nullable")]
    id: String,
    #[serde(deserialize_with = "nullable")]
    title: String,
    #[serde(deserialize_with = "nullable")]
    widget_type: String,
    config: Value,
}
#[derive(Clone, Default, Deserialize, Serialize)]
#[serde(default, rename_all = "camelCase")]
struct Definition {
    #[serde(deserialize_with = "nullable")]
    schema_version: i64,
    #[serde(deserialize_with = "nullable")]
    widgets: Vec<Widget>,
}
const UNSUPPORTED: &str =
    "Unsupported dashboard schemaVersion. This server supports schemaVersion 1.";
fn definition(raw: Value) -> Result<Definition> {
    let mut def: Definition = if raw.is_null() {
        Definition::default()
    } else {
        serde_json::from_value(raw).map_err(|_| validation("Invalid dashboard definition JSON."))?
    };
    def.clean(true)?;
    Ok(def)
}
fn dashboard_name(name: &str) -> Result<String> {
    let name = name.trim();
    if name.is_empty() {
        return Err(validation("Name is required."));
    }
    if name.chars().count() > 100 {
        return Err(validation("Name must be 100 characters or fewer."));
    }
    Ok(name.into())
}
impl Definition {
    fn clean(&mut self, validate: bool) -> Result<()> {
        if !(0..=1).contains(&self.schema_version) {
            return Err(validation(UNSUPPORTED));
        }
        self.schema_version = 1;
        if self.widgets.len() > 100 {
            return Err(validation("A dashboard can have at most 100 widgets."));
        }
        let mut ids = HashSet::new();
        for w in &mut self.widgets {
            w.title = w.title.trim().into();
            w.widget_type = w.widget_type.trim().into();
            if w.widget_type.is_empty() {
                w.widget_type = "line_chart".into()
            }
            if validate {
                w.validate()?
            }
            if w.id.is_empty()
                || w.id.len() > 20
                || !w
                    .id
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_'))
                || !ids.insert(w.id.clone())
            {
                loop {
                    w.id = format!("w_{}", &Uuid::new_v4().simple().to_string()[..8]);
                    if ids.insert(w.id.clone()) {
                        break;
                    }
                }
            }
        }
        Ok(())
    }
}
#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Input {
    organization_id: Option<i64>,
    name: Option<String>,
    description: Option<String>,
    definition: Option<Value>,
    apply_to_project_ids: Option<Vec<Uuid>>,
    project_ids: Option<Vec<Uuid>>,
    grafana: Value,
    mode: String,
    data: Value,
}
struct Board {
    id: i64,
    org: i64,
    name: String,
    description: String,
    key: Option<String>,
    created: String,
    updated: String,
    def: Definition,
}
// Go writes JSON as bytes, which SQLite stores as a BLOB even for a TEXT column.
const COLUMNS: &str = "d.id,d.organization_id,d.name,d.description,d.template_key,d.created_at,d.updated_at,CAST(d.definition AS TEXT) AS definition";
fn decode(r: &Row) -> rusqlite::Result<Board> {
    let def: Definition = serde_json::from_str(&r.get::<_, String>(7)?)
        .map_err(|e| rusqlite::Error::ToSqlConversionFailure(Box::new(e)))?;
    Ok(Board {
        id: r.get(0)?,
        org: r.get(1)?,
        name: r.get(2)?,
        description: r.get(3)?,
        key: r.get(4)?,
        created: display_date(r.get(5)?),
        updated: display_date(r.get(6)?),
        def,
    })
}
fn missing() -> Error {
    err(404, "Dashboard not found")
}
fn denied() -> Error {
    err(403, "You have read-only access to this organization")
}
fn org_role(db: &Connection, org: i64, user: i64, write: bool) -> Result<String> {
    let role: String = db
        .query_row(
            "SELECT role FROM organization_users WHERE organization_id=? AND user_id=?",
            [org, user],
            |r| r.get(0),
        )
        .optional()?
        .ok_or_else(missing)?;
    if write && role == "readonly" {
        return Err(denied());
    }
    Ok(role)
}
fn org_write(db: &Connection, org: i64, user: i64) -> Result<()> {
    org_role(db, org, user, true).map_err(|e| {
        if e.status() == 404 {
            err(404, "Organization not found")
        } else {
            e
        }
    })?;
    Ok(())
}
fn writable(db: &Connection, user: i64, id: &str) -> Result<()> {
    let role: Option<String> = db.query_row("SELECT CASE WHEN m.role IN ('owner','admin') THEN m.role ELSE COALESCE(r.role,m.role) END FROM projects p JOIN organization_users m ON m.organization_id=p.organization_id LEFT JOIN project_user_roles r ON r.project_id=p.id AND r.user_id=m.user_id WHERE p.id=? AND m.user_id=?",params![id,user],|r|r.get(0)).optional()?;
    if role.is_none_or(|r| r == "readonly") {
        return Err(err(403, "You do not have write access to this project"));
    }
    Ok(())
}
fn project_write(db: &Connection, org: i64, user: i64, id: &str) -> Result<()> {
    if !db
        .prepare("SELECT 1 FROM projects WHERE id=? AND organization_id=?")?
        .exists(params![id, org])?
    {
        return Err(validation(
            "All projects must belong to the dashboard's organization.",
        ));
    }
    writable(db, user, id)
}
fn find(db: &Connection, id: i64) -> Result<Option<Board>> {
    Ok(db
        .query_row(
            &format!("SELECT {COLUMNS} FROM dashboards d WHERE d.id=?"),
            [id],
            decode,
        )
        .optional()?)
}
fn load(db: &Connection, id: i64) -> Result<Board> {
    find(db, id)?.ok_or_else(missing)
}
fn library(db: &Connection, org: i64) -> Result<Vec<Board>> {
    Ok(db
        .prepare(&format!(
            "SELECT {COLUMNS} FROM dashboards d WHERE d.organization_id=? ORDER BY d.name,d.id"
        ))?
        .query_map([org], decode)?
        .collect::<rusqlite::Result<_>>()?)
}
fn project_boards(db: &Connection, p: &str) -> Result<Vec<Board>> {
    Ok(db.prepare(&format!("SELECT {COLUMNS} FROM dashboards d JOIN project_dashboards a ON a.dashboard_id=d.id WHERE a.project_id=? ORDER BY a.position,a.id"))?.query_map([p],decode)?.collect::<rusqlite::Result<_>>()?)
}
fn taken(db: &Connection, org: i64, name: &str, exclude: i64) -> Result<bool> {
    let same = filters::same_name(name);
    Ok(db
        .prepare("SELECT name FROM dashboards WHERE organization_id=? AND id<>?")?
        .query_map(params![org, exclude], |r| r.get::<_, String>(0))?
        .collect::<rusqlite::Result<Vec<_>>>()?
        .iter()
        .any(|n| same.is_match(n)))
}
impl Board {
    fn summary(&self) -> Value {
        json!({"id":self.id,"name":self.name,"description":self.description,"organizationId":self.org,"templateKey":self.key})
    }
    fn export(&self) -> Value {
        let mut v = json!({"schemaVersion":1,"name":self.name});
        if !self.description.is_empty() {
            v["description"] = json!(self.description)
        }
        v["widgets"] = json!(self.def.widgets);
        v
    }
    fn save(&mut self, db: &Connection, user: i64) -> Result<()> {
        self.name = dashboard_name(&self.name)?;
        if taken(db, self.org, &self.name, self.id)? {
            return Err(validation("A dashboard with this name already exists."));
        }
        self.updated = now();
        let data = json!(self.def).to_string();
        if self.id == 0 {
            self.created = self.updated.clone();
            self.id=db.query_row("INSERT INTO dashboards(organization_id,name,description,definition,template_key,created_by,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?) RETURNING id",params![self.org,self.name,self.description,data,self.key,user,self.created,self.updated],|r|r.get(0))?;
        } else {
            for w in load(db, self.id)?.def.widgets {
                if !self.def.widgets.iter().any(|a| a.id == w.id) {
                    db.execute("DELETE FROM starred_dashboard_widgets WHERE dashboard_id=? AND widget_id=?",params![self.id,w.id])?;
                }
            }
            db.execute(
                "UPDATE dashboards SET name=?,description=?,definition=?,updated_at=? WHERE id=?",
                params![self.name, self.description, data, self.updated, self.id],
            )?;
        }
        Ok(())
    }
    fn applied(&self, db: &Connection) -> Result<Vec<String>> {
        Ok(db
            .prepare("SELECT project_id FROM project_dashboards WHERE dashboard_id=? ORDER BY id")?
            .query_map([self.id], |r| r.get(0))?
            .collect::<rusqlite::Result<_>>()?)
    }
    fn remove(&self, db: &Connection, user: i64, project: &str) -> Result<()> {
        writable(db, user, project)?;
        db.execute(
            "DELETE FROM starred_dashboard_widgets WHERE project_id=? AND dashboard_id=?",
            params![project, self.id],
        )?;
        db.execute(
            "DELETE FROM project_dashboards WHERE project_id=? AND dashboard_id=?",
            params![project, self.id],
        )?;
        Ok(())
    }
    fn apply(&self, db: &Connection, user: i64, ids: &[String], replace: bool) -> Result<()> {
        let current = self.applied(db)?;
        if replace {
            for old in &current {
                if !ids.contains(old) {
                    self.remove(db, user, old)?
                }
            }
        }
        let mut seen = HashSet::new();
        for id in ids {
            if !seen.insert(id) || replace && current.contains(id) {
                continue;
            }
            project_write(db, self.org, user, id)?;
            db.execute("INSERT INTO project_dashboards(project_id,dashboard_id,position,created_at) VALUES(?,?,(SELECT COALESCE(MAX(position),-1)+1 FROM project_dashboards WHERE project_id=?),?) ON CONFLICT(project_id,dashboard_id) DO NOTHING",params![id,self.id,id,now()])?;
        }
        Ok(())
    }
}
fn default_key(framework: &str) -> Option<&'static str> {
    Some(match framework {
        "opentelemetry" => "traceway-otel-agent",
        "gin" | "fiber" | "chi" | "fasthttp" | "stdlib" | "custom" => "golang",
        "react" | "svelte" | "vuejs" | "jquery" => "browser-performance",
        "flutter" => "flutter-performance",
        "react-native" => "react-native-performance",
        "android" | "ios" => "mobile-performance",
        _ => return None,
    })
}
fn install(db: &Connection, org: i64, user: i64, key: &str, project: &str) -> Result<Board> {
    let (base, description, data): (String, String, String) = db
        .query_row(
            "SELECT name,description,definition FROM dashboard_templates WHERE key=?",
            [key],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )
        .optional()?
        .ok_or(err(404, "Dashboard template not found"))?;
    let mut name = base.trim().chars().take(100).collect::<String>();
    if !project.is_empty() && taken(db, org, &name, 0)? {
        name = format!("{name} · {project}").chars().take(100).collect()
    }
    let stem = name.clone();
    for i in 2.. {
        if !taken(db, org, &name, 0)? {
            break;
        }
        let suffix = format!(" {i}");
        name = stem.chars().take(100 - suffix.len()).collect::<String>() + &suffix;
    }
    let mut def: Definition = serde_json::from_str(&data).map_err(internal)?;
    def.clean(false)?;
    let mut board = Board {
        id: 0,
        org,
        name,
        description,
        key: Some(key.into()),
        created: String::new(),
        updated: String::new(),
        def,
    };
    board.save(db, user)?;
    Ok(board)
}
pub fn populate(
    db: &Connection,
    org: i64,
    user: i64,
    id: &str,
    name: &str,
    framework: &str,
) -> Result {
    let mut items = vec![];
    if let Some(key) = default_key(framework) {
        let b = install(db, org, user, key, name)?;
        b.apply(db, user, &[id.into()], false)?;
        items.push(b.summary());
    }
    Ok(json!({"dashboards":items}))
}
fn templates(db: &Connection, c: &Call) -> Result {
    let search = get(&c.query, "search").trim().to_lowercase();
    let category = get(&c.query, "category").trim();
    let mut items = vec![];
    let mut stmt=db.prepare("SELECT key,name,description,category,definition FROM dashboard_templates ORDER BY category,name")?;
    let mut rows = stmt.query([])?;
    while let Some(r) = rows.next()? {
        let (key, name, desc, cat): (String, String, String, String) =
            (r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?);
        if (!category.is_empty() && !category.eq_ignore_ascii_case(&cat))
            || ![&key, &name, &desc, &cat]
                .iter()
                .any(|s| s.to_lowercase().contains(&search))
        {
            continue;
        }
        let def: Definition = serde_json::from_str(&r.get::<_, String>(4)?).map_err(internal)?;
        items.push(json!({"key":key,"name":name,"description":desc,"category":cat,"widgetCount":def.widgets.len()}));
    }
    Ok(json!({"templates":items}))
}
fn organizations(db: &Connection, user: i64) -> Result {
    let mut list = vec![];
    let mut stmt=db.prepare("SELECT o.id,o.name,m.role FROM organizations o JOIN organization_users m ON m.organization_id=o.id WHERE m.user_id=? ORDER BY o.id")?;
    let mut rows = stmt.query([user])?;
    while let Some(r) = rows.next()? {
        let id = r.get(0)?;
        let mut boards = vec![];
        for b in library(db, id)? {
            boards.push(json!({"id":b.id,"name":b.name,"description":b.description,"templateKey":b.key,"widgetCount":b.def.widgets.len(),"appliedProjectIds":b.applied(db)?,"updatedAt":b.updated}))
        }
        list.push(json!({"id":id,"name":r.get::<_,String>(1)?,"role":r.get::<_,String>(2)?,"dashboards":boards}))
    }
    Ok(json!({"organizations":list}))
}
#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Export {
    #[serde(deserialize_with = "nullable")]
    schema_version: i64,
    #[serde(deserialize_with = "nullable")]
    name: String,
    #[serde(deserialize_with = "nullable")]
    description: String,
    #[serde(deserialize_with = "nullable")]
    widgets: Vec<Widget>,
}
#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Bundle {
    #[serde(deserialize_with = "nullable")]
    schema_version: i64,
    #[serde(deserialize_with = "nullable")]
    dashboards: Vec<Export>,
}
fn imported(data: &Value) -> Result<Vec<Export>> {
    if data.is_null() {
        return Err(validation("The file contains no dashboards."));
    }
    if let Ok(bundle) = Bundle::deserialize(data)
        && !bundle.dashboards.is_empty()
    {
        if !(0..=1).contains(&bundle.schema_version) {
            return Err(validation(UNSUPPORTED));
        }
        return Ok(bundle.dashboards);
    }
    let doc = Export::deserialize(data)
        .map_err(|_| validation("The file is not valid dashboard JSON."))?;
    if doc.widgets.is_empty() && doc.name.trim().is_empty() {
        return Err(validation("The file contains no dashboards."));
    }
    Ok(vec![doc])
}
fn import(
    db: &Connection,
    org: i64,
    user: i64,
    docs: Vec<Export>,
    upsert: bool,
    projects: &[String],
) -> Result {
    let mut result = vec![];
    let mut updated = 0;
    for (i, doc) in docs.into_iter().enumerate() {
        let numbered = |e: Error| validation(&format!("Dashboard {}: {}", i + 1, e.message()));
        if !(0..=1).contains(&doc.schema_version) {
            return Err(numbered(validation(UNSUPPORTED)));
        }
        let name = dashboard_name(&doc.name).map_err(numbered)?;
        let mut def = Definition {
            schema_version: 1,
            widgets: doc.widgets,
        };
        def.clean(true).map_err(|e| {
            validation(&format!(
                "Dashboard {}: {}",
                grafana::quote(&name),
                e.message()
            ))
        })?;
        let existing = if upsert {
            let same = filters::same_name(&name);
            library(db, org)?
                .into_iter()
                .find(|b| same.is_match(&b.name))
        } else {
            None
        };
        let mut b = if let Some(mut old) = existing {
            old.def = def;
            old.description = doc.description;
            updated += 1;
            old
        } else {
            let mut unique = name.clone();
            while taken(db, org, &unique, 0)? {
                unique += " (imported)";
                if unique.len() > 100 {
                    return Err(validation(&format!(
                        "A dashboard named {} already exists.",
                        grafana::quote(&name)
                    )));
                }
            }
            Board {
                id: 0,
                org,
                name: unique,
                description: doc.description,
                key: None,
                def,
                created: String::new(),
                updated: String::new(),
            }
        };
        b.save(db, user)?;
        b.apply(db, user, projects, false)?;
        result.push(b.summary());
    }
    Ok(json!({"created":result.len()-updated,"dashboards":result,"updated":updated}))
}
fn projects(ids: &Option<Vec<Uuid>>, p: Option<&Project>) -> Vec<String> {
    ids.as_ref()
        .map(|ids| ids.iter().map(ToString::to_string).collect())
        .unwrap_or_else(|| p.into_iter().map(|p| p.id.clone()).collect())
}
/// Whether the request is about an organization's dashboards alone. The dashboard sends its current project with
/// every request, so on a route that needs none, one the user cannot reach must not refuse the request.
pub fn unscoped(app: &App, c: &Call, user: i64) -> bool {
    let owned = !matches!(
        c.path.as_str(),
        "dashboards/populate-defaults" | "dashboards/starred" | "dashboards/reorder"
    ) && !(c.path == "dashboards" && c.method == "GET")
        && !c.path.ends_with("/embed-token")
        && !c.path.ends_with("/star");
    let applies = c.path == "dashboards" || c.path.ends_with("/install");
    owned
        && (!c.query.contains_key("projectId")
            || !applies
                && account::access(app, c.project_id(), user)
                    .is_err_and(|e| matches!(e.status(), 400 | 403)))
}
pub fn handle(
    db: &Connection,
    c: &Call,
    p: Option<&Project>,
    identity: &auth::Identity,
    parts: &[&str],
) -> Result {
    let user = identity.id;
    let method = c.method.as_str();
    if c.body.len() > 5 << 20 {
        return Err(err(413, "Request body too large"));
    }
    match (method, parts) {
        ("GET", ["dashboards", "library"]) => return organizations(db, user),
        ("GET", ["dashboard-templates"]) => return templates(db, c),
        ("GET", ["dashboards", "export"]) => {
            let org = get(&c.query, "organizationId")
                .parse()
                .map_err(|_| err(400, "organizationId query param is required"))?;
            org_role(db, org, user, false).map_err(|e| {
                if e.status() == 404 {
                    err(404, "Organization not found")
                } else {
                    e
                }
            })?;
            return Ok(
                json!({"schemaVersion":1,"dashboards":library(db,org)?.iter().map(Board::export).collect::<Vec<_>>()}),
            );
        }
        ("GET", ["dashboards"]) | ("POST", ["dashboards", "populate-defaults"]) => {
            let p = p.ok_or_else(invalid)?;
            let (name, framework): (String, String) = db.query_row(
                "SELECT name,framework FROM projects WHERE id=?",
                [&p.id],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )?;
            let items = project_boards(db, &p.id)?
                .iter()
                .map(Board::summary)
                .collect::<Vec<_>>();
            if method == "POST" {
                if p.readonly {
                    return Err(denied());
                }
                if !items.is_empty() {
                    return Err(validation("Project already has dashboards."));
                }
                org_write(db, p.org, user)?;
                if default_key(&framework).is_none() {
                    return Err(validation(
                        "No default dashboards are available for this project's framework.",
                    ));
                }
                return populate(db, p.org, user, &p.id, &name, &framework);
            }
            return Ok(
                json!({"canPopulateDefaults":items.is_empty()&&default_key(&framework).is_some(),"dashboards":items,"framework":framework}),
            );
        }
        ("POST", ["dashboard-templates", key, "install"]) => {
            #[derive(Default, Deserialize)]
            #[serde(default, rename_all = "camelCase")]
            struct Install {
                organization_id: Option<i64>,
                project_ids: Option<Vec<Uuid>>,
            }
            let req = parse::<Install>(&c.body)?;
            if !db
                .prepare("SELECT 1 FROM dashboard_templates WHERE key=?")?
                .exists([key])?
            {
                return Err(err(404, "Template not found"));
            }
            let org = req
                .organization_id
                .or(p.map(|p| p.org))
                .ok_or_else(|| validation("An organization is required."))?;
            org_write(db, org, user)?;
            let board = install(db, org, user, key, "")?;
            board.apply(db, user, &projects(&req.project_ids, p), false)?;
            return Ok(board.summary());
        }
        (
            "POST",
            ["dashboards"] | ["dashboards", "import", "grafana"] | ["dashboards", "import"],
        ) => {
            let raw: Value = parse(&c.body)?;
            let req: Input = serde_json::from_value(raw.clone()).map_err(|_| invalid())?;
            let docs = match parts {
                ["dashboards", "import"] => {
                    if raw.get("data").is_none() {
                        return Err(invalid());
                    }
                    if !matches!(req.mode.as_str(), "" | "create" | "upsert") {
                        return Err(validation("mode must be \"create\" or \"upsert\"."));
                    }
                    imported(&req.data)?
                }
                ["dashboards", "import", "grafana"] if raw.get("grafana").is_none() => {
                    return Err(invalid());
                }
                _ => vec![],
            };
            if identity.kind != "session"
                && (req.organization_id.is_some() || req.apply_to_project_ids.is_some())
            {
                return Err(validation(
                    "Agent imports use the selected project's organization and apply only to that project; omit organizationId and applyToProjectIds.",
                ));
            }
            let org = req
                .organization_id
                .or(p.map(|p| p.org))
                .ok_or_else(|| validation("An organization is required."))?;
            org_write(db, org, user)?;
            let ids = projects(&req.apply_to_project_ids, p);
            if parts.len() == 3 {
                return grafana::convert(db, user, org, &ids, &req.grafana);
            }
            if parts.len() == 2 {
                return import(db, org, user, docs, req.mode == "upsert", &ids);
            }
            let name = dashboard_name(&req.name.unwrap_or_default())?;
            if taken(db, org, &name, 0)? {
                return Err(validation("A dashboard with this name already exists."));
            }
            let def = definition(req.definition.unwrap_or_default())?;
            let mut b = Board {
                id: 0,
                org,
                name,
                description: req.description.unwrap_or_default(),
                def,
                key: None,
                created: String::new(),
                updated: String::new(),
            };
            b.save(db, user)?;
            b.apply(db, user, &ids, false)?;
            return Ok(b.summary());
        }
        ("GET", ["dashboards", "starred"])
        | ("PUT", ["starred-widgets", _] | ["dashboards", "reorder"]) => {
            return widgets::home(db, c, p.ok_or_else(invalid)?, parts[1]);
        }
        _ => {}
    }
    let ["dashboards", id, tail @ ..] = parts else {
        return Err(missing());
    };
    let mut req = match (method, tail) {
        ("PUT", [] | ["apply"]) | ("POST", ["copy"]) => Some(parse::<Input>(&c.body)?),
        _ => None,
    };
    if matches!((method, tail), ("PUT", ["apply"]))
        && req.as_ref().is_some_and(|r| r.project_ids.is_none())
    {
        return Err(invalid());
    }
    let change = widgets::request(c, tail)?;
    let id = id.parse().map_err(|_| err(400, "Invalid dashboard id"))?;
    // Deleting what is gone, or what the caller cannot see, is not an error.
    let mut b = match find(db, id)? {
        None if method == "DELETE" && tail.is_empty() => return Ok(json!({"deleted":true})),
        b => b.ok_or_else(missing)?,
    };
    let read = matches!(
        (method, tail),
        ("GET", _) | (_, ["widgets", _, "star"]) | ("POST", ["copy"]) | ("DELETE", ["apply", _])
    );
    if let Err(e) = org_role(db, b.org, user, !read) {
        if method == "DELETE" && tail.is_empty() && e.status() == 404 {
            return Ok(json!({"deleted":true}));
        }
        return Err(e);
    }
    match (method, tail) {
        ("GET", ["export"]) => Ok(b.export()),
        ("GET", []) => {
            let mut v = json!({"id":b.id,"organizationId":b.org,"name":b.name,"description":b.description,"templateKey":b.key,
                "createdAt":b.created,"updatedAt":b.updated,"appliedProjectIds":b.applied(db)?});
            let stars=db.prepare("SELECT widget_id FROM starred_dashboard_widgets WHERE dashboard_id=? AND project_id=?")?.query_map(params![b.id,p.map(|x|x.id.as_str())],|r|r.get(0))?.collect::<rusqlite::Result<HashSet<String>>>()?;
            v["widgets"] = Value::Array(
                b.def
                    .widgets
                    .iter()
                    .map(|w| {
                        let mut val = json!(w);
                        val["isStarred"] = json!(stars.contains(&w.id));
                        val
                    })
                    .collect(),
            );
            Ok(v)
        }
        ("PUT", []) => {
            let req = req.take().unwrap_or_default();
            if let Some(name) = req.name {
                let name = dashboard_name(&name)?;
                if taken(db, b.org, &name, b.id)? {
                    return Err(validation("A dashboard with this name already exists."));
                }
                b.name = name
            }
            if let Some(desc) = req.description {
                b.description = desc
            }
            if let Some(raw) = req.definition.filter(|d| !d.is_null()) {
                b.def = definition(raw)?
            }
            b.save(db, user)?;
            Ok(b.summary())
        }
        ("DELETE", []) => {
            db.execute("DELETE FROM dashboards WHERE id=?", [b.id])?;
            Ok(json!({"deleted":true}))
        }
        ("PUT", ["apply"]) => {
            let req = req.take().unwrap_or_default();
            if req.project_ids.is_none() {
                return Err(invalid());
            }
            b.apply(db, user, &projects(&req.project_ids, p), true)?;
            Ok(json!({"applied":true}))
        }
        ("DELETE", ["apply", pid]) => {
            b.remove(
                db,
                user,
                &Uuid::parse_str(pid)
                    .map_err(|_| err(400, "Invalid project id"))?
                    .to_string(),
            )?;
            Ok(json!({"removed":true}))
        }
        ("POST", ["copy"]) => {
            let req = req.take().unwrap_or_default();
            b.id = 0;
            b.org = req.organization_id.unwrap_or(b.org);
            org_write(db, b.org, user)?;
            if let Some(name) = req.name.filter(|n| !n.trim().is_empty()) {
                b.name = name.trim().to_string()
            }
            b.name = b.name.chars().take(100).collect();
            while taken(db, b.org, &b.name, 0)? {
                b.name += " (copy)";
                if b.name.len() > 100 {
                    return Err(validation("A dashboard with this name already exists."));
                }
            }
            b.save(db, user)?;
            if req.apply_to_project_ids.is_some() {
                b.apply(db, user, &projects(&req.apply_to_project_ids, p), false)?
            }
            Ok(b.summary())
        }
        (_, ["widgets", path @ ..]) => widgets::edit(db, c, p, user, b, path, change),
        _ => Err(missing()),
    }
}
