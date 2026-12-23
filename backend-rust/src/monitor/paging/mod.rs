use super::*;
mod contacts;
mod escalate;
mod pages;
mod rotation;
mod schedules;
pub(super) mod sms;
pub use escalate::{PageOutcome, page_key, test_page, tick, trigger};
pub use pages::ack_link;
/// Resolves a page whose subject is gone, with what is still queued for it.
pub fn resolve(db: &Connection, page: i64) -> Result<bool> {
    pages::change(db, page, None, "", true)
}
const ORG: &str = "organizations/:organizationId/";
pub fn agent(c: &Call) -> Option<(&'static str, bool)> {
    let parts = c.path.split('/').collect::<Vec<_>>();
    let m = c.method.as_str();
    let route = match (m, parts.as_slice()) {
        ("POST", ["pages"]) => "pages",
        ("POST", ["pages", "for-issues"]) => "pages/for-issues",
        ("GET", ["pages", "open-count"]) => "pages/open-count",
        ("GET", ["pages", _]) => "pages/:id",
        ("POST", ["pages", _, "acknowledge"]) => "pages/:id/acknowledge",
        ("POST", ["pages", _, "resolve"]) => "pages/:id/resolve",
        ("GET", ["escalation-policies"]) => "escalation-policies",
        ("GET" | "POST", ["organizations", _, "schedules"]) => {
            "organizations/:organizationId/schedules"
        }
        ("GET" | "PUT" | "DELETE", ["organizations", _, "schedules", _]) => {
            "organizations/:organizationId/schedules/:scheduleId"
        }
        ("GET", ["organizations", _, "schedules", _, "timeline"]) => {
            "organizations/:organizationId/schedules/:scheduleId/timeline"
        }
        ("POST", ["organizations", _, "schedules", _, "overrides"]) => {
            "organizations/:organizationId/schedules/:scheduleId/overrides"
        }
        ("DELETE", ["organizations", _, "schedules", _, "overrides", _]) => {
            "organizations/:organizationId/schedules/:scheduleId/overrides/:overrideId"
        }
        ("GET", ["oncall", "current"]) => "oncall/current",
        ("GET", ["organizations", _, "oncall", "now"]) => {
            "organizations/:organizationId/oncall/now"
        }
        ("POST", ["organizations", _, "overview", "pages"]) => {
            "organizations/:organizationId/overview/pages"
        }
        ("GET" | "POST", ["organizations", _, "teams"]) => "organizations/:organizationId/teams",
        ("PUT" | "DELETE", ["organizations", _, "teams", _]) => {
            "organizations/:organizationId/teams/:teamId"
        }
        ("PUT", ["organizations", _, "teams", _, "members"]) => {
            "organizations/:organizationId/teams/:teamId/members"
        }
        ("PUT", ["organizations", _, "teams", _, "projects"]) => {
            "organizations/:organizationId/teams/:teamId/projects"
        }
        ("GET" | "POST", ["organizations", _, "escalation-policies"]) => {
            "organizations/:organizationId/escalation-policies"
        }
        ("PUT" | "DELETE", ["organizations", _, "escalation-policies", _]) => {
            "organizations/:organizationId/escalation-policies/:id"
        }
        ("GET" | "POST", ["contact-methods"]) => "contact-methods",
        ("PUT" | "DELETE", ["contact-methods", _]) => "contact-methods/:id",
        ("POST", ["contact-methods", _, "verify"]) => "contact-methods/:id/verify",
        ("POST", ["contact-methods", _, "resend-code"]) => "contact-methods/:id/resend-code",
        ("POST", ["contact-methods", _, "test"]) => "contact-methods/:id/test",
        ("GET" | "PUT", ["user-notification-rules"]) => "user-notification-rules",
        _ => return None,
    };
    Some((
        route,
        m != "GET"
            && !matches!(
                route,
                "pages" | "pages/for-issues" | "organizations/:organizationId/overview/pages"
            ),
    ))
}

pub fn handle(
    app: &App,
    c: &Call,
    user: &auth::Identity,
) -> Result<std::result::Result<Value, Value>> {
    network::looked_up(|| serve(app, c, user))
}
fn serve(app: &App, c: &Call, user: &auth::Identity) -> Result<std::result::Result<Value, Value>> {
    let parts = c.path.split('/').collect::<Vec<_>>();
    let (route, write) = agent(c).unwrap_or(("", true));
    let org_route = route.starts_with(ORG);
    let own = matches!(parts[0], "contact-methods" | "user-notification-rules");
    let project = if (!org_route && !own) || (write && user.kind != "session") {
        Some(account::access(app, c, user.id)?)
    } else {
        None
    };
    let org = if org_route {
        parts[1].parse().map_err(|_| invalid())?
    } else {
        project.as_ref().map_or(0, |p| p.org)
    };

    let mut db = app.serve(c)?;
    let tx = db.transaction()?;
    let data = &Body(
        decode(&c.body)
            .ok()
            .or_else(|| gobind::finite(&c.body).and_then(|b| decode(&b).ok())),
    );
    let result = if own {
        let result = contacts::handle(app, &tx, c, &parts, user.id, data);
        if route == "contact-methods/:id/verify" && matches!(result, Err(Error(422, ..))) {
            // A failed code comparison consumes an attempt even though the response is a 422.
            tx.commit()?;
            return result.map(Ok);
        }
        let value = result?;
        if route == "contact-methods/:id/test" {
            tx.commit()?;
            drop(db);
            return delivery::test(
                &json!({"config":value["config"],"channelType":value["methodType"]}),
            )
            .map(Ok);
        }
        value
    } else if parts[0] == "pages" || route.ends_with("overview/pages") {
        if org_route {
            member(&tx, org, user.id, false)?;
        }
        match pages::handle(&tx, app, c, project.as_ref(), org, user.id, data)? {
            Ok(value) => value,
            conflict => return Ok(conflict),
        }
    } else {
        if org_route {
            if project.as_ref().is_some_and(|p| p.org != org) {
                return Err(err(403, "Access denied"));
            }
            member(&tx, org, user.id, write && !route.contains("/overrides"))?;
        }
        let tail = if org_route { &parts[2..] } else { &parts[..] };
        match tail[0] {
            "escalation-policies" => policies(&tx, c, tail, org, user.id, data)?,
            "teams" => teams(&tx, c, tail, org, data)?,
            "schedules" => schedules::handle(&tx, c, tail, org, user.id, data)?,
            "oncall" => current(&tx, org, project.as_ref())?,
            _ => return Err(err(404, "")),
        }
    };
    tx.commit()?;
    if own {
        super::OUTBOX.notify();
    }
    Ok(Ok(result))
}

fn member(db: &Connection, org: i64, user: i64, admin: bool) -> Result<()> {
    let role = db
        .query_row(
            "SELECT role FROM organization_users WHERE organization_id=? AND user_id=?",
            [org, user],
            |r| r.get::<_, String>(0),
        )
        .optional()?;
    if role.is_none() || admin && !matches!(role.as_deref(), Some("owner" | "admin")) {
        return Err(err(403, "Access denied"));
    }
    Ok(())
}
/// The request body as Go binds it: read only where the Go handler binds, so earlier answers win.
pub(super) struct Body(Option<Value>);
impl Body {
    fn get(&self) -> Result<&Value> {
        self.0
            .as_ref()
            .filter(|v| v.is_object() || v.is_null())
            .ok_or_else(invalid)
    }
}
fn id(s: &str, message: &str) -> Result<i64> {
    s.parse().map_err(|_| err(400, message))
}
pub(crate) fn string<'a>(v: &'a Value, k: &str) -> Result<&'a str> {
    match &v[k] {
        Value::Null => Ok(""),
        Value::String(s) => Ok(s),
        _ => Err(invalid()),
    }
}
fn integer(v: &Value, k: &str) -> Result<i64> {
    match &v[k] {
        Value::Null => Ok(0),
        n => n.as_i64().ok_or_else(invalid),
    }
}
fn flag(v: &Value, k: &str) -> Result<Option<bool>> {
    match &v[k] {
        Value::Null => Ok(None),
        Value::Bool(b) => Ok(Some(*b)),
        _ => Err(invalid()),
    }
}
fn list<'a>(v: &'a Value, k: &str) -> Result<Option<&'a [Value]>> {
    match &v[k] {
        Value::Null => Ok(None),
        Value::Array(a) => Ok(Some(a)),
        _ => Err(invalid()),
    }
}
fn integers(v: &Value, k: &str) -> Result<Option<Vec<i64>>> {
    let Some(items) = list(v, k)? else {
        return Ok(None);
    };
    items
        .iter()
        .map(|n| {
            if n.is_null() {
                Ok(0)
            } else {
                n.as_i64().ok_or_else(invalid)
            }
        })
        .collect::<Result<_>>()
        .map(Some)
}
fn uuids(v: &Value, k: &str) -> Result<Option<Vec<String>>> {
    let Some(items) = list(v, k)? else {
        return Ok(None);
    };
    items
        .iter()
        .map(|n| match n {
            Value::Null => Ok(Uuid::nil().to_string()),
            Value::String(s) => Uuid::parse_str(s)
                .map(|u| u.to_string())
                .map_err(|_| invalid()),
            _ => Err(invalid()),
        })
        .collect::<Result<_>>()
        .map(Some)
}
/// Go's zero time, which a missing or null timestamp binds to.
pub(crate) fn zero() -> DateTime<Utc> {
    DateTime::from_timestamp(-62_135_596_800, 0).unwrap()
}
/// A timestamp as Go's time.Time reads it from JSON: RFC 3339 only.
pub(crate) fn instant(v: &Value, k: &str) -> Result<Option<DateTime<Utc>>> {
    match &v[k] {
        Value::Null => Ok(None),
        Value::String(s) if s.as_bytes().get(10) == Some(&b'T') && !s.ends_with('z') => {
            DateTime::parse_from_rfc3339(s)
                .map(|t| Some(t.to_utc()))
                .map_err(|_| invalid())
        }
        _ => Err(invalid()),
    }
}
/// A nested value of a stored definition: Go leaves a struct at its zero value for null.
fn object(v: &Value) -> Result<&Value> {
    if v.is_object() || v.is_null() {
        Ok(v)
    } else {
        Err(invalid())
    }
}
/// Go's strconv.Quote.
fn quote(s: &str) -> String {
    let mut out = String::from('"');
    for c in s.chars() {
        match c {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\x07' => out.push_str("\\a"),
            '\x08' => out.push_str("\\b"),
            '\x0c' => out.push_str("\\f"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            '\x0b' => out.push_str("\\v"),
            c if (c as u32) < 0x20 || c == '\x7f' => out += &format!("\\x{:02x}", c as u32),
            c => out.push(c),
        }
    }
    out.push('"');
    out
}
fn name_length(name: &str, kind: &str) -> Result<()> {
    if name.is_empty() {
        return Err(validation(&format!("A {kind} name is required.")));
    }
    if name.len() > 100 {
        return Err(validation(&format!(
            "The {kind} name can be at most 100 characters."
        )));
    }
    Ok(())
}
fn name_free(
    db: &Connection,
    table: &str,
    org: i64,
    key: Option<i64>,
    name: &str,
    kind: &str,
) -> Result<()> {
    if db
        .prepare(&format!(
            "SELECT 1 FROM {table} WHERE organization_id=? AND lower(name)=lower(?) AND id<>?"
        ))?
        .exists(params![org, name, key.unwrap_or(0)])?
    {
        return Err(validation(&format!(
            "{kind} with this name already exists."
        )));
    }
    Ok(())
}
fn policy_shape(raw: &Value) -> Result {
    let def = object(raw)?;
    let mut steps = vec![];
    for step in list(def, "steps")?.unwrap_or_default() {
        let step = object(step)?;
        let mut targets = vec![];
        for target in list(step, "targets")?.unwrap_or_default() {
            let target = object(target)?;
            targets.push(json!({"type":string(target,"type")?,"id":integer(target,"id")?}));
        }
        steps.push(json!({"targets":targets,"delayMinutes":integer(step,"delayMinutes")?}));
    }
    let mut out = json!({"schemaVersion":integer(def,"schemaVersion")?,"steps":steps,"repeatCount":integer(def,"repeatCount")?});
    let urgency = string(def, "urgency")?;
    if !urgency.is_empty() {
        out["urgency"] = json!(urgency);
    }
    Ok(out)
}
fn policy_definition(db: &Connection, org: i64, raw: &Value) -> Result {
    let mut def = policy_shape(raw)
        .map_err(|_| validation("The escalation policy definition is not valid JSON."))?;
    let version = number(&def, "schemaVersion");
    if version != 0 && version != 1 {
        return Err(validation(&format!(
            "Unsupported escalation policy schemaVersion {version}, this server supports schemaVersion 1."
        )));
    }
    def["schemaVersion"] = json!(1);
    let steps = def["steps"].as_array().unwrap();
    if steps.is_empty() {
        return Err(validation("An escalation policy needs at least one step."));
    }
    if steps.len() > 10 {
        return Err(validation(
            "An escalation policy can have at most 10 steps.",
        ));
    }
    if !(0..=5).contains(&number(&def, "repeatCount")) {
        return Err(validation("The repeat count must be between 0 and 5."));
    }
    if !matches!(text(&def, "urgency"), "" | "auto" | "high" | "low") {
        return Err(validation("The urgency must be auto, high, or low."));
    }
    for (i, step) in steps.iter().enumerate() {
        let n = i + 1;
        let targets = step["targets"].as_array().unwrap();
        if targets.is_empty() {
            return Err(validation(&format!("Step {n} needs at least one target.")));
        }
        if targets.len() > 10 {
            return Err(validation(&format!(
                "Step {n} can have at most 10 targets."
            )));
        }
        if !(1..=1440).contains(&number(step, "delayMinutes")) {
            return Err(validation(&format!(
                "Step {n} needs a delay between 1 and 1440 minutes."
            )));
        }
        for target in targets {
            let target_id = number(target, "id");
            let (sql, problem) = match text(target, "type") {
                "schedule" => (
                    "SELECT 1 FROM oncall_schedules WHERE organization_id=? AND id=?",
                    "a schedule that does not exist in this organization",
                ),
                "team" => (
                    "SELECT 1 FROM teams WHERE organization_id=? AND id=?",
                    "a team that does not exist in this organization",
                ),
                "user" => (
                    "SELECT 1 FROM organization_users WHERE organization_id=? AND user_id=?",
                    "a user who is not a member of this organization",
                ),
                "channel" => {
                    let channel = db.query_row("SELECT c.channel_type,p.organization_id FROM notification_channels c LEFT JOIN projects p ON p.id=c.project_id WHERE c.id=?", [target_id], |r| Ok((r.get::<_, String>(0)?, r.get::<_, Option<i64>>(1)?))).optional()?;
                    let Some((kind, owner)) = channel else {
                        return Err(validation(&format!(
                            "Step {n} references a notification channel that does not exist."
                        )));
                    };
                    if kind == "escalation" {
                        return Err(validation(&format!(
                            "Step {n} cannot target an escalation channel."
                        )));
                    }
                    if owner != Some(org) {
                        return Err(validation(&format!(
                            "Step {n} references a notification channel outside this organization."
                        )));
                    }
                    continue;
                }
                other => {
                    return Err(validation(&format!(
                        "Step {n} has an unknown target type {}.",
                        quote(other)
                    )));
                }
            };
            if !db.prepare(sql)?.exists([org, target_id])? {
                return Err(validation(&format!("Step {n} references {problem}.")));
            }
        }
    }
    Ok(def)
}
fn policies(db: &Connection, c: &Call, path: &[&str], org: i64, user: i64, body: &Body) -> Result {
    let mut key = path
        .get(1)
        .map(|s| id(s, "Invalid policy ID"))
        .transpose()?;
    if let Some(key) = key
        && !db
            .prepare("SELECT 1 FROM escalation_policies WHERE id=? AND organization_id=?")?
            .exists([key, org])?
    {
        return Err(err(404, "Escalation policy not found"));
    }
    if c.method == "DELETE" {
        let key = key.unwrap_or(0);
        let used=db.prepare("SELECT c.name,c.config FROM notification_channels c JOIN projects p ON p.id=c.project_id WHERE p.organization_id=? AND channel_type='escalation' ORDER BY c.name,c.id")?.query_map([org],|r|Ok((r.get::<_,String>(0)?,r.get::<_, crate::go_json::Column>(1).map(|c| c.0)?)))?.collect::<rusqlite::Result<Vec<_>>>()?;
        let used = used
            .into_iter()
            .filter(|(_, cfg)| cfg["policyId"] == key)
            .map(|(name, _)| name)
            .collect::<Vec<_>>();
        if !used.is_empty() {
            return Err(validation(&format!(
                "This policy is used by notification channel(s): {}. Remove those channels first.",
                used.join(", ")
            )));
        }
        db.execute("DELETE FROM escalation_policies WHERE id=?", [key])?;
        return Ok(json!({"message":"Escalation policy deleted"}));
    }
    if c.method != "GET" {
        let data = body.get()?;
        let name = string(data, "name")?.trim();
        name_length(name, "policy")?;
        name_free(
            db,
            "escalation_policies",
            org,
            key,
            name,
            "An escalation policy",
        )?;
        let def = policy_definition(db, org, &data["definition"])?;
        if let Some(key) = key {
            db.execute(
                "UPDATE escalation_policies SET name=?,definition=?,updated_at=? WHERE id=?",
                params![name, def, now(), key],
            )?;
        } else {
            key=Some(db.query_row("INSERT INTO escalation_policies(organization_id,name,definition,created_by,created_at,updated_at) VALUES(?,?,?,?,?,?5) RETURNING id",params![org,name,def,user,now()],|r|r.get(0))?)
        }
    }
    let mut rows=db.prepare("SELECT id,name,definition,created_by,created_at,updated_at FROM escalation_policies WHERE organization_id=? AND (?2=0 OR id=?2) ORDER BY name")?.query_map([org,key.unwrap_or(0)],|r|Ok(json!({"id":r.get::<_,i64>(0)?,"organizationId":org,"name":r.get::<_,String>(1)?,"definition":r.get::<_, crate::go_json::Column>(2).map(|c| c.0)?,"createdBy":r.get::<_,Option<i64>>(3)?,"createdAt":display_date(r.get(4)?),"updatedAt":display_date(r.get(5)?)})))?.collect::<rusqlite::Result<Vec<_>>>()?;
    if key.is_none() {
        Ok(json!({"policies":rows}))
    } else {
        rows.pop().ok_or_else(invalid)
    }
}

fn list_teams(db: &Connection, org: i64) -> Result<Vec<Value>> {
    let mut teams=db.prepare("SELECT id,name,description,created_at,updated_at,(SELECT count(*) FROM oncall_schedules s WHERE s.team_id=t.id) FROM teams t WHERE organization_id=? ORDER BY name")?.query_map([org],|r|Ok(json!({"id":r.get::<_,i64>(0)?,"organizationId":org,"name":r.get::<_,String>(1)?,"description":r.get::<_,String>(2)?,"createdAt":display_date(r.get(3)?),"updatedAt":display_date(r.get(4)?),"memberCount":0,"projectCount":0,"scheduleCount":r.get::<_,i64>(5)?})))?.collect::<rusqlite::Result<Vec<_>>>()?;
    for team in &mut teams {
        let key = number(team, "id");
        let members=db.prepare("SELECT u.id,m.position,u.name,u.email FROM team_members m JOIN users u ON u.id=m.user_id WHERE m.team_id=? ORDER BY m.position")?.query_map([key],|r|Ok(json!({"teamId":key,"userId":r.get::<_,i64>(0)?,"position":r.get::<_,i64>(1)?,"name":r.get::<_,String>(2)?,"email":r.get::<_,String>(3)?})))?.collect::<rusqlite::Result<Vec<_>>>()?;
        let projects=db.prepare("SELECT p.id,p.name FROM project_teams t JOIN projects p ON t.project_id=p.id WHERE team_id=? ORDER BY p.name")?.query_map([key],|r|Ok(json!({"projectId":r.get::<_,String>(0)?,"name":r.get::<_,String>(1)?})))?.collect::<rusqlite::Result<Vec<_>>>()?;
        team["memberCount"] = json!(members.len());
        team["projectCount"] = json!(projects.len());
        team["members"] = json!(members);
        team["projects"] = json!(projects);
    }
    Ok(teams)
}
fn current(db: &Connection, org: i64, project: Option<&account::Project>) -> Result {
    let mut list = vec![];
    for mut team in list_teams(db, org)? {
        if project.is_some_and(|p| {
            !team["projects"]
                .as_array()
                .unwrap()
                .iter()
                .any(|v| v["projectId"] == p.id)
        }) {
            continue;
        }
        team.as_object_mut().unwrap().retain(|k, _| {
            !matches!(k.as_str(), "members" | "projects")
                && (project.is_none() || !k.ends_with("Count"))
        });
        list.push(schedules::overview(db, &team, project.is_some())?)
    }
    if project.is_some() {
        Ok(list
            .pop()
            .unwrap_or(json!({"oncall":[],"schedules":[],"team":null})))
    } else {
        Ok(json!({"teams":list}))
    }
}
fn check_policy_references(
    db: &Connection,
    org: i64,
    kind: &str,
    ids: &[i64],
    reason: &str,
) -> Result<()> {
    if ids.is_empty() {
        return Ok(());
    }
    let mut stmt = db.prepare(
        "SELECT name,definition FROM escalation_policies WHERE organization_id=? ORDER BY name,id",
    )?;
    let mut rows = stmt.query([org])?;
    let mut refs = vec![];
    while let Some(row) = rows.next()? {
        let def = row
            .get::<_, crate::go_json::Column>(1)
            .map(|c| c.0)
            .unwrap_or_default();
        let safe = def["steps"].as_array().is_some_and(|steps| {
            steps.iter().all(|s| {
                s["targets"].as_array().is_some_and(|targets| {
                    targets
                        .iter()
                        .all(|t| t["type"] != kind || !ids.contains(&number(t, "id")))
                })
            })
        });
        if !safe {
            refs.push(row.get::<_, String>(0)?);
        }
    }
    if refs.is_empty() {
        return Ok(());
    }
    Err(validation(&format!(
        "{reason} escalation policy(ies): {}. Remove those steps first.",
        refs.join(", ")
    )))
}
fn team_members(db: &Connection, org: i64, ids: &[i64]) -> Result<()> {
    let mut seen = std::collections::BTreeSet::new();
    for uid in ids {
        member(db, org, *uid, false)
            .map_err(|_| validation("Every team member must be a member of the organization."))?;
        if !seen.insert(uid) {
            return Err(validation("The same member is listed twice."));
        }
    }
    Ok(())
}
fn team_projects(db: &Connection, org: i64, team: i64, ids: &[String]) -> Result<()> {
    let mut seen = std::collections::BTreeSet::new();
    for pid in ids {
        if !seen.insert(pid) {
            return Err(validation("The same project is listed twice."));
        }
        let Some((name, owner)) = db.query_row("SELECT p.name,t.team_id FROM projects p LEFT JOIN project_teams t ON t.project_id=p.id WHERE p.id=? AND p.organization_id=?", params![pid, org], |r| Ok((r.get::<_, String>(0)?, r.get::<_, Option<i64>>(1)?))).optional()? else {
            return Err(validation("Every project must belong to this organization."));
        };
        if owner.is_some_and(|owner| owner != team) {
            return Err(validation(&format!(
                "The project \"{name}\" is already owned by another team."
            )));
        }
    }
    Ok(())
}
fn set_members(db: &Connection, team: i64, ids: &[i64]) -> Result<()> {
    db.execute("DELETE FROM team_members WHERE team_id=?", [team])?;
    for (pos, uid) in ids.iter().enumerate() {
        db.execute(
            "INSERT INTO team_members(team_id,user_id,position,created_at) VALUES(?,?,?,?)",
            params![team, uid, pos, now()],
        )?;
    }
    Ok(())
}
fn set_projects(db: &Connection, team: i64, ids: &[String]) -> Result<()> {
    db.execute("DELETE FROM project_teams WHERE team_id=?", [team])?;
    for pid in ids {
        db.execute(
            "INSERT INTO project_teams(project_id,team_id,created_at) VALUES(?,?,?)",
            params![pid, team, now()],
        )?;
    }
    Ok(())
}
fn teams(db: &Connection, c: &Call, path: &[&str], org: i64, body: &Body) -> Result {
    if c.method == "GET" {
        return Ok(json!({"teams":list_teams(db,org)?}));
    }
    let key = path.get(1).map(|s| id(s, "Invalid team ID")).transpose()?;
    if let Some(key) = key
        && !db
            .prepare("SELECT 1 FROM teams WHERE id=? AND organization_id=?")?
            .exists([key, org])?
    {
        return Err(err(404, "Team not found"));
    }
    if c.method == "DELETE" {
        let key = key.unwrap_or(0);
        check_policy_references(db, org, "team", &[key], "This team is used by")?;
        let ids = db
            .prepare("SELECT id FROM oncall_schedules WHERE team_id=? AND organization_id=?")?
            .query_map([key, org], |r| r.get::<_, i64>(0))?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        check_policy_references(
            db,
            org,
            "schedule",
            &ids,
            "Deleting this team would delete schedules used by",
        )?;
        db.execute("DELETE FROM teams WHERE id=?", [key])?;
        return Ok(json!({"message":"Team deleted"}));
    }
    let data = body.get()?;
    if let (Some(key), Some(action)) = (key, path.get(2)) {
        return if *action == "members" {
            let ids = integers(data, "userIds")?.unwrap_or_default();
            team_members(db, org, &ids)?;
            set_members(db, key, &ids)?;
            Ok(json!({"message":"Members updated"}))
        } else {
            let ids = uuids(data, "projectIds")?.unwrap_or_default();
            team_projects(db, org, key, &ids)?;
            set_projects(db, key, &ids)?;
            Ok(json!({"message":"Projects updated"}))
        };
    }
    let name = string(data, "name")?;
    let desc = string(data, "description")?;
    let members = integers(data, "memberUserIds")?;
    let projects = uuids(data, "projectIds")?;
    name_length(name, "team")?;
    name_free(db, "teams", org, key, name, "A team")?;
    if let Some(ids) = &members {
        team_members(db, org, ids)?;
    }
    let key = if let Some(key) = key {
        db.execute(
            "UPDATE teams SET name=?,description=?,updated_at=? WHERE id=?",
            params![name, desc, now(), key],
        )?;
        key
    } else {
        db.query_row("INSERT INTO teams(organization_id,name,description,created_at,updated_at) VALUES(?,?,?,?,?4) RETURNING id",params![org,name,desc,now()],|r|r.get(0))?
    };
    if let Some(ids) = &projects {
        team_projects(db, org, key, ids)?;
    }
    if let Some(ids) = &members {
        set_members(db, key, ids)?;
    }
    if let Some(ids) = &projects {
        set_projects(db, key, ids)?;
    }
    let mut result = list_teams(db, org)?
        .into_iter()
        .find(|t| t["id"] == key)
        .ok_or_else(invalid)?;
    result
        .as_object_mut()
        .unwrap()
        .retain(|k, _| !matches!(k.as_str(), "members" | "projects") && !k.ends_with("Count"));
    Ok(result)
}
