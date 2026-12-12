use super::*;

pub fn methods(db: &Connection, user: i64) -> Result<Vec<Value>> {
    Ok(db.prepare("SELECT id,method_type,config,enabled,verified,created_at FROM user_contact_methods WHERE user_id=? ORDER BY id")?.query_map([user],|r|Ok(json!({
        "id":r.get::<_,i64>(0)?,"userId":user,"methodType":r.get::<_,String>(1)?,"config":r.get::<_,Value>(2)?,"enabled":r.get::<_,bool>(3)?,"verified":r.get::<_,bool>(4)?,"createdAt":display_date(r.get(5)?)
    })))?.collect::<rusqlite::Result<_>>()?)
}

pub fn chain(db: &Connection, user: i64, urgency: &str) -> Result<Vec<Value>> {
    Ok(db.prepare("SELECT id,contact_method_id,delay_minutes FROM user_notification_rules WHERE user_id=? AND urgency=? ORDER BY position")?.query_map(params![user,urgency],|r|Ok(json!({"id":r.get::<_,i64>(0)?,"contactMethodId":r.get::<_,i64>(1)?,"delayMinutes":r.get::<_,i64>(2)?})))?.collect::<rusqlite::Result<_>>()?)
}

pub fn handle(db: &Connection, c: &Call, path: &[&str], user: i64, data: &Value) -> Result {
    let existing = methods(db, user)?;
    if path[0] == "user-notification-rules" {
        if c.method == "PUT" {
            db.execute(
                "DELETE FROM user_notification_rules WHERE user_id=?",
                [user],
            )?;
            for urgency in ["high", "low"] {
                let Some(steps) = data[urgency].as_array() else {
                    if data[urgency].is_null() {
                        continue;
                    }
                    return Err(invalid());
                };
                if steps.len() > 10 {
                    return Err(validation("Too many notification steps"));
                }
                for (i, step) in steps.iter().enumerate() {
                    let method = number(step, "contactMethodId");
                    let delay = number(step, "delayMinutes");
                    if !(0..=120).contains(&delay) || !existing.iter().any(|m| m["id"] == method) {
                        return Err(validation("Invalid notification step"));
                    }
                    db.execute("INSERT INTO user_notification_rules(user_id,urgency,position,delay_minutes,contact_method_id,created_at) VALUES(?,?,?,?,?,?)",params![user,urgency,i,delay,method,now()])?;
                }
            }
        }
        return Ok(json!({"high":chain(db,user,"high")?,"low":chain(db,user,"low")?}));
    }
    if c.method == "GET" {
        return Ok(json!({"methods":existing,"smsEnabled":false}));
    }
    let mut key = path.get(1).map(|s| id(s)).transpose()?.unwrap_or(0);
    let mut row = if key == 0 {
        json!({"enabled":true})
    } else {
        existing
            .into_iter()
            .find(|m| m["id"] == key)
            .ok_or(err(404, "Contact method not found"))?
    };
    if c.method == "DELETE" {
        db.execute(
            "DELETE FROM user_contact_methods WHERE id=? AND user_id=?",
            [key, user],
        )?;
        return Ok(json!({"message":"Contact method deleted"}));
    }
    if path.len() == 3 {
        if row["verified"] != true {
            return Err(validation("Contact method is not verified"));
        }
        let email = db.query_row("SELECT email FROM users WHERE id=?", [user], |r| {
            r.get::<_, String>(0)
        })?;
        prepare(&mut row, &email);
        return Ok(row);
    }
    for k in ["config", "enabled", "methodType"] {
        if !data[k].is_null() {
            row[k] = data[k].clone()
        }
    }
    let kind = text(&row, "methodType");
    if !matches!(kind, "email" | "slack" | "pushover" | "telegram") {
        return Err(validation("Unsupported contact method"));
    }
    let cfg = &row["config"];
    if kind == "email" {
        let addr = text(cfg, "email");
        if !addr.is_empty() {
            adapters::validate(kind, &json!({"recipients":[addr]}))?
        }
    } else {
        adapters::validate(kind, cfg)?;
    }
    let enabled = row["enabled"].as_bool().ok_or_else(invalid)?;
    if key == 0 {
        key=db.query_row("INSERT INTO user_contact_methods(user_id,method_type,config,enabled,created_at,verified) VALUES(?,?,?,?,?,true) RETURNING id",params![user,kind,cfg,enabled,now()],|r|r.get(0))?;
    } else {
        db.execute("UPDATE user_contact_methods SET method_type=?,config=?,enabled=?,verified=true WHERE id=? AND user_id=?",params![kind,cfg,enabled,key,user])?;
    }
    methods(db, user)?
        .into_iter()
        .find(|m| m["id"] == key)
        .ok_or_else(invalid)
}

pub fn prepare(method: &mut Value, account: &str) {
    if method["methodType"] == "email" {
        let addr = text(&method["config"], "email");
        method["config"] = json!({"recipients":[if addr.is_empty(){account}else{addr}]});
    }
}
