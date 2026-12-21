use super::*;
use chrono::Duration;
fn schedule(r: &Row) -> rusqlite::Result<Value> {
    Ok(
        json!({"id":r.get::<_,i64>("id")?,"organizationId":r.get::<_,i64>("organization_id")?,"teamId":r.get::<_,i64>("team_id")?,
        "name":r.get::<_,String>("name")?,"description":r.get::<_,String>("description")?,"timezone":r.get::<_,String>("timezone")?,"definition":r.get::<_, crate::go_json::Column>("definition").map(|c| c.0)?,
        "createdBy":r.get::<_,Option<i64>>("created_by")?,"createdAt":display_date(r.get("created_at")?),"updatedAt":display_date(r.get("updated_at")?)}),
    )
}
fn overrides(db: &Connection, key: i64) -> Result<Vec<Value>> {
    Ok(db.prepare("SELECT id,user_id,start_at,end_at,created_by,created_at FROM oncall_overrides WHERE schedule_id=? ORDER BY created_at,id")?.query_map([key],|r|Ok(json!({
        "id":r.get::<_,i64>(0)?,"scheduleId":key,"userId":r.get::<_,i64>(1)?,"startAt":display_date(r.get(2)?),"endAt":display_date(r.get(3)?),
        "createdBy":r.get::<_,Option<i64>>(4)?,"createdAt":display_date(r.get(5)?)
    })))?.collect::<rusqlite::Result<_>>()?)
}
fn users(db: &Connection, org: i64) -> Result {
    let mut out = json!({});
    let mut stmt=db.prepare("SELECT u.id,u.name,u.email FROM organization_users m JOIN users u ON u.id=m.user_id WHERE m.organization_id=?")?;
    let mut rows = stmt.query([org])?;
    while let Some(r) = rows.next()? {
        out[r.get::<_, i64>(0)?.to_string()] =
            json!({"name":r.get::<_,String>(1)?,"email":r.get::<_,String>(2)?})
    }
    Ok(out)
}

pub fn active(db: &Connection, org: i64, key: i64, at: DateTime<Utc>) -> Result<Option<i64>> {
    let Some(s) = db
        .query_row(
            "SELECT * FROM oncall_schedules WHERE organization_id=? AND id=?",
            [org, key],
            schedule,
        )
        .optional()?
    else {
        return Ok(None);
    };
    // A stored schedule that no longer resolves pages nobody rather than holding up the escalation.
    match rotation::resolve(&s, &overrides(db, key)?, at, at + Duration::nanoseconds(1)) {
        Ok((_, shifts)) => Ok(shifts.first().map(|s| s.user_id)),
        Err(e) => {
            monitoring::capture_ctx(format!(
                "schedule {key} definition no longer parses, resolving to nobody on call: {e:?}"
            ));
            Ok(None)
        }
    }
}

pub fn overview(db: &Connection, team: &Value, project: bool) -> Result {
    let org = number(team, "organizationId");
    let names = users(db, org)?;
    let mut schedules = vec![];
    let mut oncall = std::collections::BTreeMap::new();
    let rows = db
        .prepare(
            "SELECT * FROM oncall_schedules WHERE organization_id=? AND team_id=? ORDER BY name",
        )?
        .query_map([org, number(team, "id")], schedule)?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    let at = Utc::now();
    for s in rows {
        let (_, shifts) = rotation::resolve(
            &s,
            &overrides(db, number(&s, "id"))?,
            at,
            at + Duration::days(35),
        )?;
        let mut v = json!({"name":s["name"],"id":s["id"]});
        let describe = |uid: i64| {
            let mut p = names[uid.to_string()].clone();
            p["userId"] = json!(uid);
            p
        };
        let current = shifts.first().filter(|h| h.start == at);
        if let Some(h) = current {
            oncall.insert(h.user_id, describe(h.user_id));
        }
        if !project {
            let next = shifts.iter().find(|h| h.start > at);
            v["oncall"] = json!(
                current
                    .map(|h| describe(h.user_id))
                    .into_iter()
                    .collect::<Vec<_>>()
            );
            v["until"] = json!(current.map(|h| h.end));
            v["nextUp"] = json!(next.map(|h| describe(h.user_id)));
            v["nextAt"] = json!(next.map(|h| h.start));
        }
        schedules.push(v)
    }
    let mut result = json!({"team":team,"schedules":schedules});
    if project {
        result["oncall"] = json!(oncall.into_values().collect::<Vec<_>>())
    }
    Ok(result)
}
pub fn handle(
    db: &Connection,
    c: &Call,
    path: &[&str],
    org: i64,
    user: i64,
    body: &Body,
) -> Result {
    let path_key = path
        .get(1)
        .map(|s| id(s, "Invalid schedule ID"))
        .transpose()?;
    let key = path_key.unwrap_or(0);
    let load = |key| {
        db.query_row(
            "SELECT * FROM oncall_schedules WHERE id=? AND organization_id=?",
            [key, org],
            schedule,
        )
        .optional()?
        .ok_or(err(404, "Schedule not found"))
    };
    let s = if path_key.is_none() {
        Value::Null
    } else {
        load(key)?
    };
    match (c.method.as_str(), path.get(2).copied()) {
        ("GET", None) if path_key.is_none() => {
            let rows = db
                .prepare("SELECT * FROM oncall_schedules WHERE organization_id=? ORDER BY name")?
                .query_map([org], schedule)?
                .collect::<rusqlite::Result<Vec<_>>>()?;
            Ok(json!({"schedules":rows}))
        }
        ("GET", None) => Ok(json!({"schedule":s,"overrides":overrides(db,key)?})),
        ("GET", Some("timeline")) => {
            let from = date(get(&c.query, "from"))?;
            let to = date(get(&c.query, "to"))?;
            if to <= from || to - from > Duration::days(62) {
                return Err(err(400, "The timeline range can span at most 62 days"));
            }
            let (layers, shifts) = rotation::resolve(&s, &overrides(db, key)?, from, to)?;
            Ok(
                json!({"from":from,"to":to,"schedule":{"id":key,"name":s["name"],"teamId":s["teamId"],"timezone":s["timezone"]},"layers":layers,"final":shifts,"users":users(db,org)?}),
            )
        }
        ("POST", Some("overrides")) => {
            let data = body.get()?;
            let target = integer(data, "userId")?;
            let start = instant(data, "startAt")?.unwrap_or_else(zero);
            let end = instant(data, "endAt")?.unwrap_or_else(zero);
            if end <= start {
                return Err(validation("The override must end after it starts."));
            }
            if end - start > Duration::days(30) {
                return Err(validation("An override can last at most 30 days."));
            }
            member(db, org, target, false).map_err(|_| {
                validation("The covering user must be a member of the organization.")
            })?;
            let oid:i64=db.query_row("INSERT INTO oncall_overrides(schedule_id,user_id,start_at,end_at,created_by,created_at) VALUES(?,?,?,?,?,?) RETURNING id",params![key,target,stamp(start),stamp(end),user,now()],|r|r.get(0))?;
            overrides(db, key)?
                .into_iter()
                .find(|v| v["id"] == oid)
                .ok_or_else(invalid)
        }
        ("DELETE", Some("overrides")) => {
            let oid = id(path[3], "Invalid override ID")?;
            let o = overrides(db, key)?
                .into_iter()
                .find(|v| v["id"] == oid)
                .ok_or(err(404, "Override not found"))?;
            if o["userId"] != user && o["createdBy"] != user {
                member(db, org, user, true).map_err(|_| {
                    err(
                        403,
                        "Only the creator, the covering user, or an admin can delete an override",
                    )
                })?
            }
            db.execute(
                "DELETE FROM oncall_overrides WHERE id=? AND schedule_id=?",
                [oid, key],
            )?;
            Ok(json!({"message":"Override deleted"}))
        }
        ("DELETE", None) => {
            check_policy_references(db, org, "schedule", &[key], "This schedule is used by")?;
            db.execute(
                "DELETE FROM oncall_schedules WHERE id=? AND organization_id=?",
                [key, org],
            )?;
            Ok(json!({"message":"Schedule deleted"}))
        }
        ("POST" | "PUT", None) => {
            let data = body.get()?;
            let name = string(data, "name")?;
            let description = string(data, "description")?;
            let team = integer(data, "teamId")?;
            let mut tz = string(data, "timezone")?.to_owned();
            name_length(name, "schedule")?;
            if !db
                .prepare("SELECT 1 FROM teams WHERE id=? AND organization_id=?")?
                .exists([team, org])?
            {
                return Err(validation(
                    "The schedule must belong to a team in this organization.",
                ));
            }
            name_free(db, "oncall_schedules", org, path_key, name, "A schedule")?;
            if tz.is_empty() {
                tz = db
                    .query_row(
                        "SELECT timezone FROM organizations WHERE id=?",
                        [org],
                        |r| r.get::<_, Option<String>>(0),
                    )
                    .optional()?
                    .flatten()
                    .filter(|tz| !tz.is_empty())
                    .unwrap_or_else(|| "UTC".into());
            }
            rotation::timezone(&tz)?;
            let definition = rotation::canonical(db, org, &data["definition"])?;
            let key = if path_key.is_none() {
                db.query_row("INSERT INTO oncall_schedules(organization_id,team_id,name,description,timezone,definition,created_by,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?8) RETURNING id",params![org,team,name,description,tz,definition,user,now()],|r|r.get(0))?
            } else {
                db.execute("UPDATE oncall_schedules SET team_id=?,name=?,description=?,timezone=?,definition=?,updated_at=? WHERE id=?",params![team,name,description,tz,definition,now(),key])?;
                key
            };
            load(key)
        }
        _ => Err(err(404, "")),
    }
}
