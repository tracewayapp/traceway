use super::*;
#[cfg(feature = "pgch")]
use crate::remote::params_from_iter;
#[cfg(not(feature = "pgch"))]
use rusqlite::params_from_iter;
use std::collections::BTreeSet;

fn hash<'a>(key: &'a str, kind: &str) -> &'a str {
    if matches!(kind, "new_error" | "error_regression" | "error_impact") {
        key.split_once('|').map_or("", |(_, s)| s)
    } else {
        ""
    }
}
pub(super) fn page(r: &Row) -> rusqlite::Result<Value> {
    let s = |k: &str| r.get::<_, String>(k);
    let n = |k: &str| r.get::<_, i64>(k);
    let num = |k: &str| r.get::<_, Option<i64>>(k);
    let time = |k: &str| r.get::<_, Option<String>>(k).map(|s| s.map(display_date));
    let kind = s("rule_type")?;
    let key = s("dedup_key")?;
    Ok(
        json!({"id":n("id")?,"organizationId":n("organization_id")?,"projectId":s("project_id")?,"policyId":num("policy_id")?,"policySnapshot":r.get::<_, crate::go_json::Column>("policy_snapshot").map(|c| c.0)?,
        "ruleId":num("rule_id")?,"ruleName":s("rule_name")?,"ruleType":kind,"subject":s("subject")?,"body":s("body")?,"url":s("url")?,"severity":s("severity")?,"urgency":s("urgency")?,"status":s("status")?,
        "eventCount":n("event_count")?,"lastEventAt":time("last_event_at")?,"escalationLevel":n("escalation_level")?,"repeatIteration":n("repeat_iteration")?,"nextEscalationAt":time("next_escalation_at")?,"lastEscalatedAt":time("last_escalated_at")?,
        "acknowledgedBy":num("acknowledged_by")?,"acknowledgedVia":s("acknowledged_via")?,"acknowledgedAt":time("acknowledged_at")?,"resolvedBy":num("resolved_by")?,"resolvedAt":time("resolved_at")?,"createdAt":time("created_at")?,"updatedAt":time("updated_at")?,"issueHash":hash(&key,&kind)}),
    )
}
fn users(db: &Connection, org: i64) -> Result {
    let mut names = std::collections::BTreeMap::new();
    let mut stmt=db.prepare("SELECT u.id,u.name FROM users u JOIN organization_users m ON m.user_id=u.id WHERE m.organization_id=?")?;
    let mut rows = stmt.query([org])?;
    while let Some(row) = rows.next()? {
        names.insert(row.get::<_, i64>(0)?.to_string(), row.get::<_, String>(1)?);
    }
    Ok(json!(names))
}
fn named(mut p: Value, names: &Value) -> Value {
    for k in ["acknowledgedBy", "resolvedBy"] {
        if let Some(uid) = p[k].as_i64()
            && let Some(n) = names.get(uid.to_string()).filter(|n| *n != "")
        {
            p[format!("{k}Name")] = n.clone()
        }
    }
    p
}
pub(super) fn change(
    db: &Connection,
    key: i64,
    user: Option<i64>,
    via: &str,
    resolve: bool,
) -> Result<bool> {
    let time = now();
    let changed = if resolve {
        db.execute("UPDATE pages SET status='resolved',resolved_by=?,resolved_at=?2,next_escalation_at=NULL,updated_at=?2 WHERE id=?3 AND status<>'resolved'",params![user,time,key])?
    } else {
        db.execute("UPDATE pages SET status='acknowledged',acknowledged_by=?,acknowledged_at=?2,next_escalation_at=NULL,updated_at=?2,acknowledged_via=?3 WHERE id=?4 AND status='open'",params![user,time,via,key])?
    };
    if changed == 1 {
        // Acquire locks in the same order as the outbox worker that finalizes a send.
        let cancel_key = format!("page:{key}");
        db.execute(
            "UPDATE notification_outbox SET status='cancelled',sent_at=?
             WHERE cancel_key=? AND status IN ('pending','sending')",
            params![time, cancel_key],
        )?;
        db.execute(
            "UPDATE page_notifications SET status='cancelled',sent_at=? WHERE page_id=?
             AND status='pending' AND id IN (SELECT page_notification_id FROM notification_outbox
             WHERE cancel_key=? AND status='cancelled')",
            params![time, key, cancel_key],
        )?;
    }
    Ok(changed == 1)
}
pub fn ack_link(app: &App, c: &Call, token: &str) -> Result {
    let missing = || err(404, "Page not found");
    if !token.starts_with("twk_") || !(40..=64).contains(&token.len()) {
        return Err(missing());
    }
    let mut db = app.serve(c)?;
    let tx = db.transaction()?;
    let (p,uid,name)=tx.query_row("SELECT p.*,n.user_id AS recipient,pr.name AS project_name FROM pages p JOIN page_notifications n ON n.page_id=p.id JOIN projects pr ON pr.id=p.project_id WHERE n.ack_token_hash=? AND p.status<>'resolved'",[auth::hash(token)],|r|Ok((page(r)?,r.get::<_,Option<i64>>("recipient")?,r.get::<_,String>("project_name")?))).optional()?.ok_or_else(missing)?;
    if c.method == "POST" {
        let changed = change(&tx, number(&p, "id"), uid, "link", false)?;
        tx.commit()?;
        return Ok(if changed {
            json!({"acknowledgedBy":uid,"status":"acknowledged"})
        } else {
            json!({"status":"acknowledged"})
        });
    }
    let names = users(&tx, number(&p, "organizationId"))?;
    let field = |k: &str| p[k].clone();
    let v = json!({"subject":field("subject"),"body":field("body"),"severity":field("severity"),
        "urgency":field("urgency"),"status":field("status"),"ruleName":field("ruleName"),"projectName":name,
        "eventCount":field("eventCount"),"lastEventAt":field("lastEventAt"),"createdAt":field("createdAt"),
        "acknowledgedAt":field("acknowledgedAt"),"acknowledgedByName":names[p["acknowledgedBy"].to_string()]});
    Ok(v)
}

fn list(db: &Connection, org: i64, project: Option<&account::Project>, body: &Body) -> Result {
    let data = body.get()?;
    let status = match string(data, "status")? {
        "" if project.is_none() => "active",
        status => status,
    };
    let (search, from, to) = if project.is_none() {
        (
            string(data, "search")?,
            instant(data, "fromDate")?,
            instant(data, "toDate")?,
        )
    } else {
        ("", None, None)
    };
    let page_request: groups::Page =
        serde_json::from_value(data["pagination"].clone()).map_err(|_| invalid())?;
    let offset = page_request.offset()?;
    if !matches!(status, "" | "active" | "open" | "acknowledged" | "resolved") {
        return Err(err(400, "Invalid status filter"));
    }
    if let (Some(from), Some(to)) = (from, to)
        && to < from
    {
        return Err(validation(
            "The end of the range must not be before its start",
        ));
    }
    let names = users(db, org)?;
    let mut conditions = "p.organization_id=?1".to_string();
    let mut args = vec![org.to_string()];
    let mut add = |clause: &str, value: String| {
        conditions += " AND ";
        conditions += clause;
        args.push(value);
    };
    if let Some(project) = project {
        add("p.project_id=?", project.id.clone())
    } else {
        let search = search.to_lowercase();
        if !search.is_empty() {
            add(
                "(lower(p.subject) LIKE ?2 ESCAPE '\\' OR lower(p.rule_name) LIKE ?2 ESCAPE '\\')",
                telemetry::like_pattern(&search),
            )
        }
        for (at, cond) in [(from, "p.created_at>=?"), (to, "p.created_at<=?")] {
            if let Some(at) = at {
                add(cond, stamp(at))
            }
        }
    }
    match status {
        "active" => conditions += " AND p.status<>'resolved'",
        "" => {}
        _ => add("p.status=?", status.into()),
    }
    let source = format!("FROM pages p JOIN projects pr ON pr.id=p.project_id WHERE {conditions}");
    let total = db.query_row(
        &format!("SELECT COUNT(*) {source}"),
        params_from_iter(args.iter()),
        |r| r.get::<_, usize>(0),
    )?;
    let sql = format!(
        "SELECT p.*,pr.name AS project_name {source} ORDER BY p.created_at DESC,p.id DESC LIMIT {} OFFSET {offset}",
        page_request.page_size
    );
    let rows = db
        .prepare(&sql)?
        .query_map(params_from_iter(args.iter()), |r| {
            let mut v = named(page(r)?, &names);
            if project.is_none() {
                v["projectName"] = json!(r.get::<_, String>("project_name")?)
            }
            Ok(v)
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    if project.is_some() {
        return Ok(json!({"data":rows,"pagination":page_request.response(total)}));
    }
    let open = db.query_row(
        "SELECT count(*) FROM pages WHERE organization_id=? AND status='open'",
        [org],
        |r| r.get::<_, usize>(0),
    )?;
    Ok(json!({"data":rows,"openPagesCount":open,"pagination":page_request.response(total)}))
}
pub fn handle(
    db: &Connection,
    app: &App,
    c: &Call,
    p: Option<&account::Project>,
    org: i64,
    user: i64,
    body: &Body,
) -> Result<std::result::Result<Value, Value>> {
    let parts = c.path.split('/').collect::<Vec<_>>();
    if parts.len() == 1 || p.is_none() {
        return list(db, org, p, body).map(Ok);
    }
    let p = p.unwrap();
    let at = now();
    if parts[1] == "open-count" {
        return Ok(Ok(
            json!({"count":db.query_row("SELECT count(*) FROM pages WHERE project_id=? AND status='open'",[&p.id],|r|r.get::<_,usize>(0))?}),
        ));
    }
    if parts[1] == "for-issues" {
        let hashes: Vec<String> =
            serde_json::from_value(body.get()?["hashes"].clone()).map_err(|_| invalid())?;
        if hashes.len() > 100 {
            return Err(validation("a maximum of 100 issues can be checked at once"));
        }
        let mut count = 0;
        for h in hashes.into_iter().collect::<BTreeSet<_>>() {
            count+=db.query_row("SELECT count(*) FROM pages WHERE project_id=? AND status<>'resolved' AND rule_type IN ('new_error','error_regression','error_impact') AND dedup_key LIKE ?",params![p.id,format!("%|{h}")],|r|r.get::<_,i64>(0))?;
        }
        return Ok(Ok(json!({"count":count})));
    }
    let bulk = parts[1].starts_with("bulk-");
    let resolve = c.path.ends_with("resolve");
    let mut archive = false;
    let keys = if bulk {
        let required = |_| err(400, "ids array is required");
        let data = body.get().map_err(required)?;
        let ids = integers(data, "ids").map_err(required)?.unwrap_or_default();
        if resolve {
            archive = flag(data, "archiveIssues")
                .map_err(required)?
                .unwrap_or(false);
        }
        if ids.is_empty() {
            return Err(required(invalid()));
        }
        if ids.len() > 100 {
            return Err(validation(&format!(
                "a maximum of 100 pages can be {} at once",
                if resolve { "resolved" } else { "acknowledged" }
            )));
        }
        ids
    } else {
        archive = resolve && body.0.as_ref().is_some_and(|d| d["archiveIssue"] == true);
        vec![id(parts[1], "Invalid page ID")?]
    };
    let mut changed = 0;
    let mut hashes = BTreeSet::new();
    for key in keys {
        let Some(row) = db
            .query_row(
                "SELECT * FROM pages WHERE id=? AND project_id=?",
                params![key, p.id],
                page,
            )
            .optional()?
        else {
            if bulk {
                continue;
            }
            return Err(err(404, "Page not found"));
        };
        if c.method == "GET" {
            let names = users(db, org)?;
            let notifications=db.prepare("SELECT id,level,iteration,user_id,target_desc,method_type,status,error_msg,scheduled_for,created_at,sent_at FROM page_notifications WHERE page_id=? ORDER BY id")?.query_map([key],|r|Ok(json!({
                "id":r.get::<_,i64>(0)?,"pageId":key,"level":r.get::<_,i64>(1)?,"iteration":r.get::<_,i64>(2)?,"userId":r.get::<_,Option<i64>>(3)?,"targetDesc":r.get::<_,String>(4)?,"methodType":r.get::<_,String>(5)?,"status":r.get::<_,String>(6)?,"errorMsg":r.get::<_,String>(7)?,"scheduledFor":r.get::<_,Option<String>>(8)?.map(display_date),"createdAt":display_date(r.get(9)?),"sentAt":r.get::<_,Option<String>>(10)?.map(display_date)
            })))?.collect::<rusqlite::Result<Vec<_>>>()?;
            return Ok(Ok(
                json!({"notifications":notifications,"page":named(row,&names),"users":names}),
            ));
        }
        let h = text(&row, "issueHash");
        if archive && bulk && !h.is_empty() {
            hashes.insert(h.to_string());
        }
        if !change(db, key, Some(user), "dashboard", resolve)? {
            if bulk {
                continue;
            }
            return Ok(Err(if resolve {
                json!({"error":"Page is already resolved","status":"resolved"})
            } else {
                json!({"error":"Page is not open","status":row["status"]})
            }));
        }
        changed += 1;
        if archive && !bulk {
            if h.is_empty() {
                return Err(validation("This page is not linked to an issue"));
            }
            if p.readonly {
                return Err(err(
                    403,
                    "Your role in this project is read-only, so archiving the issue is not permitted.",
                ));
            }
            hashes.insert(h.to_string());
        }
    }
    if bulk && !hashes.is_empty() && p.readonly {
        return Err(err(
            403,
            "Your role in this project is read-only, so archiving the issues is not permitted.",
        ));
    }
    if !hashes.is_empty() {
        let mut store = app.store()?;
        let tx = store.transaction()?;
        for h in &hashes {
            tx.prepare_cached("INSERT OR REPLACE INTO archived_exceptions(project_id,exception_hash,archived_at) VALUES(?,?,?)")?.execute(telemetry::params![p.id,h,at])?;
        }
        tx.commit()?;
    }
    Ok(Ok(match (bulk, resolve) {
        (true, true) => json!({"archivedIssues":hashes.len(),"resolved":changed}),
        (true, false) => json!({"acknowledged":changed}),
        (false, true) => json!({"archivedIssue":archive,"message":"Page resolved"}),
        (false, false) => json!({"message":"Page acknowledged"}),
    }))
}
