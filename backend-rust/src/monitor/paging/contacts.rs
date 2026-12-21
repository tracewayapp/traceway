use super::*;

pub fn methods(db: &Connection, user: i64) -> Result<Vec<Value>> {
    Ok(db.prepare("SELECT id,method_type,config,enabled,verified,created_at FROM user_contact_methods WHERE user_id=? ORDER BY id")?.query_map([user],|r|Ok(json!({
        "id":r.get::<_,i64>(0)?,"userId":user,"methodType":r.get::<_,String>(1)?,"config":r.get::<_,Value>(2)?,"enabled":r.get::<_,bool>(3)?,"verified":r.get::<_,bool>(4)?,"createdAt":display_date(r.get(5)?)
    })))?.collect::<rusqlite::Result<_>>()?)
}

pub fn chain(db: &Connection, user: i64, urgency: &str) -> Result<Vec<Value>> {
    Ok(db.prepare("SELECT id,contact_method_id,delay_minutes FROM user_notification_rules WHERE user_id=? AND urgency=? ORDER BY position")?.query_map(params![user,urgency],|r|Ok(json!({"id":r.get::<_,i64>(0)?,"contactMethodId":r.get::<_,i64>(1)?,"delayMinutes":r.get::<_,i64>(2)?})))?.collect::<rusqlite::Result<_>>()?)
}

pub fn handle(
    app: &App,
    db: &Connection,
    c: &Call,
    path: &[&str],
    user: i64,
    body: &Body,
) -> Result {
    let existing = methods(db, user)?;
    if path[0] == "user-notification-rules" {
        if c.method == "PUT" {
            let data = body.get()?;
            let mut chains = vec![];
            for urgency in ["high", "low"] {
                let mut steps = vec![];
                for step in list(data, urgency)?.unwrap_or_default() {
                    let step = object(step)?;
                    steps.push((
                        integer(step, "contactMethodId")?,
                        integer(step, "delayMinutes")?,
                    ));
                }
                chains.push((urgency, steps));
            }
            if chains.iter().any(|(_, steps)| steps.len() > 10) {
                return Err(validation("A chain can have at most 10 steps."));
            }
            for (method, delay) in chains.iter().flat_map(|(_, steps)| steps) {
                if !(0..=120).contains(delay) {
                    return Err(validation(
                        "Step delays must be between 0 and 120 minutes.",
                    ));
                }
                if !existing.iter().any(|m| m["id"] == *method) {
                    return Err(validation(
                        "Every step must reference one of your own contact methods.",
                    ));
                }
            }
            db.execute(
                "DELETE FROM user_notification_rules WHERE user_id=?",
                [user],
            )?;
            for (urgency, steps) in chains {
                for (i, (method, delay)) in steps.into_iter().enumerate() {
                    db.execute("INSERT INTO user_notification_rules(user_id,urgency,position,delay_minutes,contact_method_id,created_at) VALUES(?,?,?,?,?,?)",params![user,urgency,i,delay,method,now()])?;
                }
            }
        }
        return Ok(json!({"high":chain(db,user,"high")?,"low":chain(db,user,"low")?}));
    }
    if c.method == "GET" {
        return Ok(json!({"methods":existing,"smsEnabled":sms::enabled()}));
    }
    let path_key = path
        .get(1)
        .map(|s| id(s, "Invalid contact method ID"))
        .transpose()?;
    let mut key = path_key.unwrap_or(0);
    let mut row = if path_key.is_none() {
        json!({"enabled":true})
    } else {
        existing
            .into_iter()
            .find(|m| m["id"] == key)
            .ok_or(err(404, "Contact method not found"))?
    };
    if c.method == "DELETE" {
        sms::cancel(db, key)?;
        db.execute(
            "DELETE FROM user_contact_methods WHERE id=? AND user_id=?",
            [key, user],
        )?;
        return Ok(json!({"message":"Contact method deleted"}));
    }
    if path.len() == 3 {
        if path[2] == "verify" {
            return sms::verify(db, key, body.get()?);
        }
        if path[2] == "resend-code" {
            if row["methodType"] != "sms" {
                return Err(validation("Only phone numbers need verification."));
            }
            if row["verified"] == true {
                return Err(validation("This phone number is already verified."));
            }
            sms::begin(app, db, key, &row["config"])?;
            return Ok(json!({"message":"Verification code sent"}));
        }
        if row["methodType"] == "sms" && !sms::enabled() {
            return Err(validation(sms::UNAVAILABLE));
        }
        if row["verified"] != true {
            return Err(validation("Verify this phone number before testing it."));
        }
        let email = db.query_row("SELECT email FROM users WHERE id=?", [user], |r| {
            r.get::<_, String>(0)
        })?;
        prepare(&mut row, &email);
        return Ok(row);
    }
    let data = body.get()?;
    let kind = string(data, "methodType")?;
    let enabled = flag(data, "enabled")?;
    let old = row.clone();
    if !data["config"].is_null() {
        row["config"] = data["config"].clone()
    }
    if !kind.is_empty() {
        row["methodType"] = json!(kind)
    }
    if let Some(enabled) = enabled {
        row["enabled"] = json!(enabled)
    }
    let kind = text(&row, "methodType");
    if !matches!(kind, "email" | "slack" | "pushover" | "telegram" | "sms") {
        return Err(validation(
            "Method type must be one of: email, slack, pushover, telegram, sms.",
        ));
    }
    let cfg = &row["config"];
    let reverify = kind == "sms"
        && (old["methodType"] != "sms" || cfg["phoneNumber"] != old["config"]["phoneNumber"]);
    if kind == "sms" {
        if reverify && !sms::enabled() {
            return Err(validation(sms::UNAVAILABLE));
        }
        sms::validate(cfg)?;
    } else if kind == "email" {
        let addr = text(cfg, "email");
        if !addr.is_empty() {
            adapters::validate(kind, &json!({"recipients":[addr]}))?
        }
    } else {
        adapters::validate(kind, cfg)?;
        if kind == "slack" && (!data["config"].is_null() || old["methodType"] != kind) {
            network::outbound(text(cfg, "webhookUrl"))?;
        }
    }
    let enabled = row["enabled"].as_bool().ok_or_else(invalid)?;
    if path_key.is_none() {
        if methods(db, user)?
            .iter()
            .any(|m| m["methodType"] == kind && m["config"] == *cfg)
        {
            return Err(validation("You already have this contact method."));
        }
        key=db.query_row("INSERT INTO user_contact_methods(user_id,method_type,config,enabled,created_at,verified) VALUES(?,?,?,?,?,true) RETURNING id",params![user,kind,cfg,enabled,now()],|r|r.get(0))?;
    } else {
        let verified = kind != "sms" || (!reverify && old["verified"] == true);
        db.execute("UPDATE user_contact_methods SET method_type=?,config=?,enabled=?,verified=? WHERE id=? AND user_id=?",params![kind,cfg,enabled,verified,key,user])?;
        if kind != "sms" && old["methodType"] == "sms" {
            sms::cancel(db, key)?;
        }
    }
    if reverify {
        sms::begin(app, db, key, cfg)?;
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
