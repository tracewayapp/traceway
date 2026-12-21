use super::*;

pub(crate) fn role(db: &Connection, org: i64, user: i64) -> Result<Option<String>> {
    Ok(db
        .query_row(
            "SELECT role FROM organization_users WHERE organization_id=? AND user_id=?",
            [org, user],
            |r| r.get(0),
        )
        .optional()?)
}
fn members(db: &Connection, org: i64) -> Result {
    Ok(Value::Array(db.prepare_cached("SELECT u.id,u.email,u.name,m.role,m.created_at
        FROM organization_users m JOIN users u ON m.user_id=u.id WHERE m.organization_id=? ORDER BY m.created_at")?
        .query_map([org],|r|Ok(json!({
            "id":r.get::<_,i64>(0)?,"email":r.get::<_,String>(1)?,"name":r.get::<_,String>(2)?,
            "role":r.get::<_,String>(3)?,"createdAt":display_date(r.get(4)?)
        })))?.collect::<rusqlite::Result<Vec<_>>>()?))
}
fn activity(db: &Connection, org: i64, c: &Call) -> Result {
    let param = |key: &str, default: usize| {
        get(&c.query, key)
            .parse()
            .ok()
            .filter(|n: &usize| *n > 0)
            .unwrap_or(default)
    };
    let page = groups::Page {
        page: param("page", 1),
        page_size: param("pageSize", 25).min(100),
    };
    let total = db.query_row(
        "SELECT COUNT(*) FROM agent_write_events WHERE organization_id=?",
        [org],
        |r| r.get(0),
    )?;
    let rows=db.prepare_cached("SELECT e.*,coalesce(p.name,'') AS project_name,coalesce(u.email,'') AS user_email,
        coalesce(t.name,c.name,'') AS credential_name
        FROM agent_write_events e
        LEFT JOIN projects p ON p.id=e.project_id
        LEFT JOIN users u ON u.id=e.user_id
        LEFT JOIN personal_access_tokens t ON t.id=e.credential_ref AND e.credential_kind='pat'
        LEFT JOIN oauth_clients c ON c.id=e.credential_ref AND e.credential_kind='oauth'
        WHERE e.organization_id=? ORDER BY e.created_at DESC LIMIT ? OFFSET ?")?
        .query_map(params![org,page.page_size,page.offset()?],|r|{
            let text=|key:&str|r.get::<_,String>(key);
            Ok(json!({
                "id":text("id")?,"organizationId":org,"projectId":text("project_id")?,
                "projectName":text("project_name")?,"userId":r.get::<_,i64>("user_id")?,
                "userEmail":text("user_email")?,"credentialKind":text("credential_kind")?,
                "credentialRef":text("credential_ref")?,"credentialName":text("credential_name")?,
                "method":text("method")?,"route":text("route")?,"path":text("path")?,
                "statusCode":r.get::<_,u16>("status_code")?,"createdAt":display_date(text("created_at")?)
            }))
        })?.collect::<rusqlite::Result<Vec<_>>>()?;
    Ok(json!({"data":rows,"pagination":page.response(total)}))
}
fn requested(c: &Call, allowed: &[&str]) -> Result<String> {
    #[derive(Deserialize)]
    struct Request {
        role: String,
    }
    let Request { role } = parse(&c.body)?;
    if !allowed.contains(&role.as_str()) {
        return Err(invalid());
    }
    Ok(role)
}
pub fn handle(app: &App, c: &Call, user: i64) -> Result {
    let mut parts = c.path.split('/').skip(1);
    let org = parts
        .next()
        .and_then(|s| s.parse::<i64>().ok())
        .ok_or_else(invalid)?;
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let admin = role(&tx, org, user)?.unwrap_or_default();
    if !matches!(admin.as_str(), "admin" | "owner") {
        return Err(err(403, "Admin or owner access required"));
    }
    let parts = parts.collect::<Vec<_>>();
    let method = c.method.as_str();
    let target = match (method, parts.as_slice()) {
        ("GET", ["settings"]) => {
            let (org_info,enabled)=tx.query_row("SELECT name,timezone,created_at,agent_write_enabled FROM organizations WHERE id=?",[org],|r|Ok((json!({"id":org,"name":r.get::<_,String>(0)?,"timezone":r.get::<_,String>(1)?,"createdAt":display_date(r.get(2)?)}),r.get::<_,bool>(3)?))).optional()?.ok_or(err(404, "Organization not found"))?;
            return Ok(
                json!({"organization":org_info,"members":members(&tx,org)?,"invitations":recovery::pending(&tx,org)?,"agentWriteEnabled":enabled,"userRole":admin}),
            );
        }
        ("PUT", ["settings"]) => {
            #[derive(Deserialize)]
            struct Settings {
                timezone: String,
            }
            let Settings { timezone: zone } =
                parse(&c.body).map_err(|_| err(400, "Invalid request"))?;
            if zone.is_empty() {
                return Err(err(400, "Invalid request"));
            }
            if zone != "Local" && zone.parse::<chrono_tz::Tz>().is_err() {
                return Err(err(400, "Invalid timezone"));
            }
            tx.execute(
                "UPDATE organizations SET timezone=? WHERE id=?",
                params![zone, org],
            )?;
            tx.commit()?;
            return Ok(json!({"timezone":zone}));
        }
        ("GET", ["members"]) => return members(&tx, org),
        ("GET", ["agent-activity"]) => return activity(&tx, org, c),
        ("PUT", ["agent-access"]) => {
            #[derive(Deserialize)]
            struct Access {
                #[serde(rename = "agentWriteEnabled")]
                enabled: Option<bool>,
            }
            let Access { enabled } = parse(&c.body).map_err(|_| err(400, "Invalid request"))?;
            let enabled = enabled.ok_or_else(|| validation("agentWriteEnabled is required"))?;
            tx.execute(
                "UPDATE organizations SET agent_write_enabled=? WHERE id=?",
                params![enabled, org],
            )?;
            tx.commit()?;
            return Ok(json!({"agentWriteEnabled":enabled}));
        }
        (_, ["members", id, ..]) => id.parse::<i64>().map_err(|_| err(400, "Invalid user ID"))?,
        _ => return Err(err(404, "")),
    };
    let next = match (method, parts.as_slice()) {
        ("PUT", ["members", _]) => requested(c, &["admin", "user", "readonly"])?,
        ("PUT", ["members", _, "project-roles", id]) => {
            let project = Uuid::parse_str(id)
                .map_err(|_| err(400, "Invalid project ID"))?
                .to_string();
            let next = requested(c, &["default", "user", "readonly"])?;
            if !tx
                .prepare_cached("SELECT 1 FROM projects WHERE id=? AND organization_id=?")?
                .exists(params![project, org])?
            {
                return Err(err(404, "Project not found in this organization"));
            }
            next
        }
        ("DELETE", ["members", _]) if target == user => {
            return Err(err(403, "Cannot remove yourself from the organization"));
        }
        _ => String::new(),
    };
    let current =
        role(&tx, org, target)?.ok_or(err(404, "User is not a member of this organization"))?;
    let reply = match (method, parts.as_slice()) {
        ("DELETE", ["members", _]) => {
            if current == "owner" {
                return Err(err(403, "Cannot remove the owner from the organization"));
            }
            if current == admin {
                return Err(err(403, "Cannot remove a member with the same role"));
            }
            tx.execute(
                "DELETE FROM organization_users WHERE organization_id=? AND user_id=?",
                [org, target],
            )?;
            for (table, col, parent) in [
                ("team_members", "team_id", "teams"),
                ("project_user_roles", "project_id", "projects"),
                ("oncall_overrides", "schedule_id", "oncall_schedules"),
            ] {
                tx.execute(&format!("DELETE FROM {table} WHERE user_id=? AND {col} IN (SELECT id FROM {parent} WHERE organization_id=?)"),[target,org])?;
            }
            let schedules = tx
                .prepare("SELECT id,definition FROM oncall_schedules WHERE organization_id=?")?
                .query_map([org], |r| Ok((r.get::<_, i64>(0)?, r.get::<_, Value>(1)?)))?
                .collect::<rusqlite::Result<Vec<_>>>()?;
            for (key, mut def) in schedules {
                let Some(layers) = def["layers"].as_array_mut() else {
                    continue;
                };
                let mut changed = false;
                layers.retain_mut(|layer| {
                    let Some(ids) = layer["userIds"].as_array_mut() else {
                        return true;
                    };
                    let count = ids.len();
                    ids.retain(|v| *v != target);
                    changed |= count != ids.len();
                    !ids.is_empty()
                });
                if changed {
                    tx.execute(
                        "UPDATE oncall_schedules SET definition=?,updated_at=? WHERE id=?",
                        params![def, now(), key],
                    )?;
                }
            }
            json!({"message":"Member removed"})
        }
        ("PUT", ["members", _]) => {
            if current == "owner" {
                return Err(err(403, "Cannot change the owner's role"));
            }
            if current == admin {
                return Err(err(403, "Only owners can change another admin's role"));
            }
            if next == "admin" && admin != "owner" {
                return Err(err(403, "Only owners can promote members to admin"));
            }
            if target == user {
                return Err(err(403, "Cannot change your own role"));
            }
            tx.execute(
                "UPDATE organization_users SET role=? WHERE organization_id=? AND user_id=?",
                params![next, org, target],
            )?;
            json!({"message":"Role updated"})
        }
        ("GET", ["members", _, "project-roles"]) => {
            let projects=tx.prepare_cached("SELECT p.id,p.name,p.framework,r.role FROM projects p
                LEFT JOIN project_user_roles r ON p.id=r.project_id AND r.user_id=?
                WHERE p.organization_id=? ORDER BY p.created_at")?
                .query_map([target,org],|r|Ok(json!({"projectId":r.get::<_,String>(0)?,
                    "name":r.get::<_,String>(1)?,"framework":r.get::<_,String>(2)?,"role":r.get::<_,Option<String>>(3)?})))?
                .collect::<rusqlite::Result<Vec<_>>>()?;
            json!({"orgRole":current,"projectRoles":projects})
        }
        ("PUT", ["members", _, "project-roles", id]) => {
            let project = Uuid::parse_str(id).map_err(internal)?.to_string();
            if next == "default" {
                tx.execute(
                    "DELETE FROM project_user_roles WHERE project_id=? AND user_id=?",
                    params![project, target],
                )?;
            } else {
                if matches!(current.as_str(), "owner" | "admin") {
                    return Err(validation(
                        "Owners and admins always have full access to every project",
                    ));
                }
                tx.execute("INSERT INTO project_user_roles(project_id,user_id,role,created_at) VALUES(?,?,?,?)
                    ON CONFLICT(project_id,user_id) DO UPDATE SET role=excluded.role",params![project,target,next,now()])?;
            }
            json!({"message":"Project role updated"})
        }
        _ => return Err(err(404, "")),
    };
    tx.commit()?;
    Ok(reply)
}
