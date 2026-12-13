use super::*;
mod contacts;
mod escalate;
mod pages;
mod rotation;
mod schedules;
pub(super) mod sms;
pub use escalate::{page_key, test_page, tick, trigger};
pub use pages::ack_link;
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

pub fn handle(app: &App, c: &Call, user: &auth::Identity, created: bool) -> Result {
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
    let run = || {
        let mut db = app.db()?;
        let tx = db.transaction()?;
        let data = if c.body.is_empty() {
            json!({})
        } else {
            parse(&c.body)?
        };
        let result = if own {
            if let Some((max, seconds)) = match (route, c.method.as_str()) {
                ("contact-methods", "POST") => Some((20, 600)),
                ("contact-methods/:id", "PUT") => Some((30, 600)),
                ("contact-methods/:id/test", _) => Some((10, 600)),
                ("contact-methods/:id/verify", _) => Some((10, 60)),
                ("contact-methods/:id/resend-code", _) => Some((3, 300)),
                _ => None,
            } {
                app.limit_key(format!("{} {route}", user.id), max, seconds)?;
            }
            let result = contacts::handle(app, &tx, c, &parts, user.id, &data);
            if route == "contact-methods/:id/verify" && matches!(result, Err(Error(422, ..))) {
                // A failed code comparison consumes an attempt even though the response is a 422.
                tx.commit()?;
                return result;
            }
            let value = result?;
            if route == "contact-methods/:id/test" {
                tx.commit()?;
                drop(db);
                return delivery::test(
                    &json!({"config":value["config"],"channelType":value["methodType"]}),
                );
            }
            value
        } else if parts[0] == "pages" || route.ends_with("overview/pages") {
            if org_route {
                member(&tx, org, user.id, false)?;
            }
            pages::handle(&tx, app, c, project.as_ref(), org, user.id, &data)?
        } else {
            if org_route {
                if project.as_ref().is_some_and(|p| p.org != org) {
                    return Err(err(403, "Access denied"));
                }
                member(&tx, org, user.id, write && !route.contains("/overrides"))?;
            }
            let tail = if org_route { &parts[2..] } else { &parts[..] };
            match tail[0] {
                "escalation-policies" => policies(&tx, c, tail, org, user.id, &data)?,
                "teams" => teams(&tx, c, tail, org, &data)?,
                "schedules" => schedules::handle(&tx, c, tail, org, user.id, &data)?,
                "oncall" => current(&tx, org, project.as_ref())?,
                _ => return Err(err(404, "")),
            }
        };
        tx.commit()?;
        Ok(result)
    };
    if write && user.kind != "session" {
        account::agent_write(
            app,
            c,
            project.as_ref().ok_or_else(invalid)?,
            user,
            if created { 201 } else { 200 },
            run,
        )
    } else {
        run()
    }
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
fn id(s: &str) -> Result<i64> {
    s.parse().ok().filter(|n| *n > 0).ok_or_else(invalid)
}
fn valid_name(db: &Connection, table: &str, org: i64, key: i64, name: &str) -> Result<()> {
    if name.is_empty() || name.len() > 100 {
        return Err(validation("Name must have between 1 and 100 characters"));
    }
    if db
        .prepare(&format!(
            "SELECT 1 FROM {table} WHERE organization_id=? AND lower(name)=lower(?) AND id<>?"
        ))?
        .exists(params![org, name, key])?
    {
        return Err(validation("Name already in use"));
    }
    Ok(())
}
fn policies(db: &Connection, c: &Call, path: &[&str], org: i64, user: i64, data: &Value) -> Result {
    let mut key = path.get(1).map(|s| id(s)).transpose()?.unwrap_or(0);
    if key != 0
        && !db
            .prepare("SELECT 1 FROM escalation_policies WHERE id=? AND organization_id=?")?
            .exists([key, org])?
    {
        return Err(err(404, "Policy not found"));
    }
    if c.method == "DELETE" {
        let configs=db.prepare("SELECT c.config FROM notification_channels c JOIN projects p ON p.id=c.project_id WHERE p.organization_id=? AND channel_type='escalation'")?.query_map([org],|r|r.get::<_,Value>(0))?.collect::<rusqlite::Result<Vec<_>>>()?;
        if configs.iter().any(|cfg| cfg["policyId"] == key) {
            return Err(validation("This policy is used by a channel"));
        }
        db.execute("DELETE FROM escalation_policies WHERE id=?", [key])?;
        return Ok(json!({"message":"Escalation policy deleted"}));
    }
    if c.method != "GET" {
        let name = text(data, "name").trim();
        valid_name(db, "escalation_policies", org, key, name)?;
        let mut def = data["definition"].clone();
        let steps = def["steps"]
            .as_array()
            .filter(|a| (1..=10).contains(&a.len()))
            .ok_or_else(|| validation("Provide between 1 and 10 steps"))?;
        if !(0..=5).contains(&number(&def, "repeatCount"))
            || !matches!(text(&def, "urgency"), "" | "auto" | "low" | "high")
        {
            return Err(validation("Invalid policy settings"));
        }
        for step in steps {
            if !(1..=1440).contains(&number(step, "delayMinutes")) {
                return Err(validation("Delay must be between 1 and 1440 minutes"));
            }
            let targets = step["targets"]
                .as_array()
                .filter(|t| (1..=10).contains(&t.len()))
                .ok_or_else(|| validation("Provide between 1 and 10 targets"))?;
            for target in targets {
                let sql = match text(target, "type") {
                    "user" => {
                        "SELECT 1 FROM organization_users WHERE organization_id=? AND user_id=?"
                    }
                    "team" => "SELECT 1 FROM teams WHERE organization_id=? AND id=?",
                    "schedule" => "SELECT 1 FROM oncall_schedules WHERE organization_id=? AND id=?",
                    "channel" => {
                        "SELECT 1 FROM notification_channels c JOIN projects p ON p.id=c.project_id WHERE p.organization_id=? AND c.id=? AND c.channel_type<>'escalation'"
                    }
                    _ => return Err(validation("Invalid escalation target")),
                };
                if !db.prepare(sql)?.exists([org, number(target, "id")])? {
                    return Err(validation("Unknown escalation target"));
                }
            }
        }
        def["schemaVersion"] = json!(1);
        def["repeatCount"] = json!(number(&def, "repeatCount"));
        if key == 0 {
            key=db.query_row("INSERT INTO escalation_policies(organization_id,name,definition,created_by,created_at,updated_at) VALUES(?,?,?,?,?,?5) RETURNING id",params![org,name,def,user,now()],|r|r.get(0))?
        } else {
            db.execute(
                "UPDATE escalation_policies SET name=?,definition=?,updated_at=? WHERE id=?",
                params![name, def, now(), key],
            )?;
        }
    }
    let mut rows=db.prepare("SELECT id,name,definition,created_by,created_at,updated_at FROM escalation_policies WHERE organization_id=? AND (?2=0 OR id=?2) ORDER BY name")?.query_map([org,key],|r|Ok(json!({"id":r.get::<_,i64>(0)?,"organizationId":org,"name":r.get::<_,String>(1)?,"definition":r.get::<_,Value>(2)?,"createdBy":r.get::<_,Option<i64>>(3)?,"createdAt":display_date(r.get(4)?),"updatedAt":display_date(r.get(5)?)})))?.collect::<rusqlite::Result<Vec<_>>>()?;
    if key == 0 {
        Ok(json!({"policies":rows}))
    } else {
        rows.pop().ok_or_else(invalid)
    }
}

fn list_teams(db: &Connection, org: i64) -> Result<Vec<Value>> {
    let mut teams=db.prepare("SELECT id,name,description,created_at,updated_at,(SELECT count(*) FROM oncall_schedules s WHERE s.team_id=t.id) FROM teams t WHERE organization_id=? ORDER BY name")?.query_map([org],|r|Ok(json!({"id":r.get::<_,i64>(0)?,"organizationId":org,"name":r.get::<_,String>(1)?,"description":r.get::<_,String>(2)?,"createdAt":display_date(r.get(3)?),"updatedAt":display_date(r.get(4)?),"scheduleCount":r.get::<_,i64>(5)?})))?.collect::<rusqlite::Result<Vec<_>>>()?;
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
            .unwrap_or(json!({"team":null,"schedules":[],"oncall":[]})))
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
        let def = row.get::<_, Value>(1).unwrap_or_default();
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
fn teams(db: &Connection, c: &Call, path: &[&str], org: i64, data: &Value) -> Result {
    if c.method == "GET" {
        return Ok(json!({"teams":list_teams(db,org)?}));
    }
    let mut key = path.get(1).map(|s| id(s)).transpose()?.unwrap_or(0);
    if key != 0
        && !db
            .prepare("SELECT 1 FROM teams WHERE id=? AND organization_id=?")?
            .exists([key, org])?
    {
        return Err(err(404, "Team not found"));
    }
    if c.method == "DELETE" {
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
    let action = path.get(2).copied().unwrap_or("");
    if action.is_empty() {
        let name = text(data, "name").trim();
        valid_name(db, "teams", org, key, name)?;
        let desc = text(data, "description");
        if key == 0 {
            key=db.query_row("INSERT INTO teams(organization_id,name,description,created_at,updated_at) VALUES(?,?,?,?,?4) RETURNING id",params![org,name,desc,now()],|r|r.get(0))?
        } else {
            db.execute(
                "UPDATE teams SET name=?,description=?,updated_at=? WHERE id=?",
                params![name, desc, now(), key],
            )?;
        }
    }
    if c.method == "POST" || action == "members" {
        db.execute("DELETE FROM team_members WHERE team_id=?", [key])?;
        let ids = &data[if action == "members" {
            "userIds"
        } else {
            "memberUserIds"
        }];
        let mut seen = std::collections::BTreeSet::new();
        if !ids.is_null() && !ids.is_array() {
            return Err(invalid());
        }
        for v in ids.as_array().into_iter().flatten() {
            let uid = v.as_i64().ok_or_else(invalid)?;
            member(db, org, uid, false).map_err(|_| validation("Unknown member"))?;
            let pos = seen.len();
            if seen.insert(uid) {
                db.execute(
                    "INSERT INTO team_members(team_id,user_id,position,created_at) VALUES(?,?,?,?)",
                    params![key, uid, pos, now()],
                )?;
            }
        }
        if action == "members" {
            return Ok(json!({"message":"Members updated"}));
        }
    }
    if c.method == "POST" || action == "projects" {
        db.execute("DELETE FROM project_teams WHERE team_id=?", [key])?;
        if !data["projectIds"].is_null() && !data["projectIds"].is_array() {
            return Err(invalid());
        }
        for v in data["projectIds"].as_array().into_iter().flatten() {
            let pid = v.as_str().ok_or_else(invalid)?;
            if !db
                .prepare("SELECT 1 FROM projects WHERE id=? AND organization_id=?")?
                .exists(params![pid, org])?
            {
                return Err(validation("Unknown project"));
            }
            db.execute("INSERT INTO project_teams(project_id,team_id,created_at) VALUES(?,?,?) ON CONFLICT(project_id) DO UPDATE SET team_id=excluded.team_id",params![pid,key,now()])?;
        }
        if action == "projects" {
            return Ok(json!({"message":"Projects updated"}));
        }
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
