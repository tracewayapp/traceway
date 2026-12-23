use super::*;

pub fn methods(db: &Connection, user: i64) -> Result<Vec<Value>> {
    Ok(db.prepare("SELECT id,method_type,config,enabled,verified,created_at FROM user_contact_methods WHERE user_id=? ORDER BY id")?.query_map([user],|r|Ok(json!({
        "id":r.get::<_,i64>(0)?,"userId":user,"methodType":r.get::<_,String>(1)?,"config":r.get::<_, crate::go_json::Column>(2).map(|c| c.0)?,"enabled":r.get::<_,bool>(3)?,"verified":r.get::<_,bool>(4)?,"createdAt":display_date(r.get(5)?)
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
                    return Err(validation("Step delays must be between 0 and 120 minutes."));
                }
                let Some(m) = existing.iter().find(|m| m["id"] == *method) else {
                    return Err(validation(
                        "Every step must reference one of your own contact methods.",
                    ));
                };
                if m["enabled"] != true {
                    return Err(validation(
                        "A step references a disabled contact method. Enable it first.",
                    ));
                }
                if m["verified"] != true {
                    let number = phone(&m["config"].to_string());
                    let label = match (text(m, "methodType"), number.as_str()) {
                        ("sms", "") => "this phone number",
                        ("sms", number) => number,
                        _ => "this contact method",
                    };
                    return Err(validation(&format!(
                        "Verify {label} before using it in a rule."
                    )));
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
            .iter()
            .find(|m| m["id"] == key)
            .cloned()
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
    let raw = gobind::member(&c.body, "config");
    let given = raw
        .as_deref()
        .map(|raw| crate::go_json::from_str::<Value>(raw).unwrap_or_default());
    let old = row.clone();
    if path_key.is_none() {
        if kind == "sms" && !sms::enabled() {
            return Err(validation(sms::UNAVAILABLE));
        }
        let view = validate(kind, raw.as_deref())?;
        if let Some(cfg) = &given
            && existing
                .iter()
                .any(|m| m["methodType"] == kind && normal(&m["config"]) == normal(cfg))
        {
            return Err(validation("You already have this contact method."));
        }
        let cfg = given.clone().unwrap_or_else(|| json!({}));
        let enabled = enabled.unwrap_or(true);
        key=db.query_row("INSERT INTO user_contact_methods(user_id,method_type,config,enabled,created_at,verified) VALUES(?,?,?,?,?,true) RETURNING id",params![user,kind,cfg.to_string(),enabled,now()],|r|r.get(0))?;
        if kind == "sms" {
            sms::begin(app, db, key, &view)?;
        }
    } else {
        let kind = if kind.is_empty() {
            text(&old, "methodType")
        } else {
            kind
        };
        let changed = kind != old["methodType"];
        let stored = old["config"].to_string();
        let source = raw.as_deref().unwrap_or(&stored);
        if raw.is_some() || changed {
            validate(kind, Some(source))?;
        }
        let cfg = given.as_ref().unwrap_or(&old["config"]);
        let reverify = kind == "sms" && (changed || phone(source) != phone(&stored));
        if reverify && !sms::enabled() {
            return Err(validation(sms::UNAVAILABLE));
        }
        let enabled = enabled.or(old["enabled"].as_bool()).unwrap_or(true);
        let verified = kind != "sms" || (!reverify && old["verified"] == true);
        db.execute("UPDATE user_contact_methods SET method_type=?,config=?,enabled=?,verified=? WHERE id=? AND user_id=?",params![kind,cfg.to_string(),enabled,verified,key,user])?;
        if kind != "sms" && old["methodType"] == "sms" {
            sms::cancel(db, key)?;
        }
        if reverify {
            sms::begin(app, db, key, &json!({ "phoneNumber": phone(source) }))?;
        }
    }
    let mut method = methods(db, user)?
        .into_iter()
        .find(|m| m["id"] == key)
        .ok_or_else(invalid)?;
    if path_key.is_none() {
        method["config"] = given.unwrap_or_default();
    }
    Ok(method)
}

/// How the delivery log names a contact method: its owner's address, never one they typed in.
pub fn target(method: &Value, account: &str, name: &str) -> String {
    let raw = method["config"].to_string();
    match text(method, "methodType") {
        "email" => match field(&raw, "email") {
            own if own.is_empty() => format!("{account} (email)"),
            own => format!("{} (email)", masked(&own)),
        },
        "sms" => match phone(&raw) {
            n if n.is_empty() => "sms".into(),
            n if n.len() <= 4 => "*** (sms)".into(),
            n => format!("***{} (sms)", &n[n.ceil_char_boundary(n.len() - 4)..]),
        },
        kind => format!("{name} ({kind})"),
    }
}
fn masked(email: &str) -> String {
    match email.rfind('@').filter(|at| *at > 0) {
        Some(at) => {
            let first = email.chars().next().map(String::from).unwrap_or_default();
            format!("{first}***{}", &email[at..])
        }
        None => email.into(),
    }
}

fn field(raw: &str, key: &'static str) -> String {
    let fields: gobind::Fields = match key {
        "email" => &[("email", gobind::Go::Text)],
        _ => &[("phoneNumber", gobind::Go::Text)],
    };
    let view = gobind::unmarshal(raw.as_bytes(), "", "", fields).unwrap_or_default();
    text(&view, key).into()
}
fn phone(raw: &str) -> String {
    field(raw, "phoneNumber")
}

// Go compares configs after a round trip through `any`, where every number is a float64.
fn normal(v: &Value) -> Value {
    match v {
        Value::Number(n) => json!(n.as_f64()),
        Value::Array(a) => a.iter().map(normal).collect(),
        Value::Object(o) => o.iter().map(|(k, v)| (k.clone(), normal(v))).collect(),
        v => v.clone(),
    }
}

fn validate(kind: &str, raw: Option<&str>) -> Result {
    if !matches!(kind, "email" | "slack" | "pushover" | "telegram" | "sms") {
        return Err(validation(
            "Method type must be one of: email, slack, pushover, telegram, sms.",
        ));
    }
    if kind == "email" {
        let view = match raw {
            None => json!({}),
            Some(raw) => gobind::unmarshal(raw.as_bytes(), "", "", &[("email", gobind::Go::Text)])
                .map_err(|_| validation("Invalid email configuration."))?,
        };
        let addr = text(&view, "email");
        if !addr.is_empty() && !address(addr) {
            return Err(validation("The email address is not valid."));
        }
        if addr.len() > 254 {
            return Err(validation("The email address is too long."));
        }
        return Ok(view);
    }
    let view = adapters::decode(kind, raw)?;
    if kind == "sms" {
        sms::validate(&view)?;
        return Ok(view);
    }
    adapters::validate(kind, &view)?;
    if kind == "slack" {
        network::outbound(text(&view, "webhookUrl"))?;
    }
    Ok(view)
}

// Go's net/mail sets no length limits, so a plain dot-atom address passes at any length.
fn address(s: &str) -> bool {
    let atom = |part: &str| {
        part.split('.').all(|a| {
            !a.is_empty()
                && a.chars().all(|c| {
                    !c.is_ascii() || c.is_ascii_graphic() && !"()<>[]:;@\\,\".".contains(c)
                })
        })
    };
    mail::recipients(&json!({ "recipients": [s] })).is_ok()
        || s.split_once('@').is_some_and(|(l, d)| atom(l) && atom(d))
}

pub fn prepare(method: &mut Value, account: &str) {
    if method["methodType"] == "email" {
        let addr = field(&method["config"].to_string(), "email");
        method["config"] = json!({"recipients":[if addr.is_empty(){account}else{&addr}]});
    }
}
