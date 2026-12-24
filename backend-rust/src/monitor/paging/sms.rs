use super::*;
use subtle::ConstantTimeEq;

pub const UNAVAILABLE: &str =
    "SMS is not available on this Traceway instance because no Twilio credentials are configured.";
pub fn enabled() -> bool {
    let set = |k| env::var(k).is_ok_and(|s| !s.is_empty());
    set("TWILIO_ACCOUNT_SID")
        && set("TWILIO_AUTH_TOKEN")
        && (set("TWILIO_FROM_NUMBER") || set("TWILIO_MESSAGING_SERVICE_SID"))
}
pub fn validate(cfg: &Value) -> Result<()> {
    let number = text(cfg, "phoneNumber").strip_prefix('+').unwrap_or("");
    if !(2..=15).contains(&number.len())
        || number.starts_with('0')
        || !number.bytes().all(|b| b.is_ascii_digit())
    {
        return Err(validation(
            "The phone number must be in international E.164 format (e.g. +12025550123).",
        ));
    }
    Ok(())
}
pub fn cancel(db: &Connection, id: i64) -> Result<()> {
    db.execute(
        "UPDATE notification_outbox SET status='cancelled',sent_at=? WHERE cancel_key=? AND status IN ('pending','sending')",
        params![now(),format!("verify:{id}")],
    )?;
    Ok(())
}
pub fn begin(app: &App, db: &Connection, id: i64, cfg: &Value) -> Result<()> {
    if !enabled() {
        return Err(validation(UNAVAILABLE));
    }
    validate(cfg)?;
    let number = auth::hash(text(cfg, "phoneNumber"));
    app.limits
        .check(format!("sms:{number}"), 3, Duration::from_secs(3600))
    .map_err(|_| {
        err(
            429,
            "Too many verification codes were sent to this number recently. Try again in an hour.",
        )
    })?;
    let code = loop {
        let mut bytes = [0; 4];
        openssl::rand::rand_bytes(&mut bytes).map_err(internal)?;
        let n = u32::from_ne_bytes(bytes);
        if n < 4_294_000_000 {
            break format!("{:06}", n % 1_000_000);
        }
    };
    cancel(db, id)?;
    db.execute("UPDATE user_contact_methods SET verified=false,verification_code_hash=?,verification_attempts=0,verification_expires_at=? WHERE id=?",params![auth::hash(&code),stamp(Utc::now()+chrono::Duration::minutes(10)),id])?;
    let msg =
        json!({"Subject":format!("Your Traceway verification code is {code}"),"Severity":"info"});
    let t = now();
    db.execute("INSERT INTO notification_outbox(kind,adapter_type,adapter_config,message,next_attempt_at,created_at,cancel_key) VALUES('verification','sms',?,?,?,?,?)",params![cfg,msg,t,t,format!("verify:{id}")])?;
    Ok(())
}
pub fn verify(db: &Connection, id: i64, data: &Value) -> Result {
    let code = string(data, "code")?.trim();
    let (verified,valid,attempts,hash):(bool,bool,i64,String)=db.query_row("SELECT verified,coalesce(verification_expires_at>=?,false),verification_attempts,verification_code_hash FROM user_contact_methods WHERE id=?",params![now(),id],|r|Ok((r.get(0)?,r.get(1)?,r.get(2)?,r.get(3)?)))?;
    if verified {
        return Ok(json!({"verified":true}));
    }
    if !valid {
        return Err(validation("The code has expired. Request a new one."));
    }
    if attempts>=5||db.execute("UPDATE user_contact_methods SET verification_attempts=verification_attempts+1 WHERE id=? AND verification_code_hash=? AND verification_attempts<5",params![id,hash])?!=1{
        return Err(validation("Too many attempts. Request a new code."))
    }
    if !bool::from(auth::hash(code).as_bytes().ct_eq(hash.as_bytes())) {
        return Err(validation("The code is not correct."));
    }
    db.execute("UPDATE user_contact_methods SET verified=true,verification_code_hash='',verification_expires_at=NULL,verification_attempts=0 WHERE id=?", [id])?;
    cancel(db, id)?;
    Ok(json!({"verified":true}))
}

pub fn request(
    client: &reqwest::blocking::Client,
    cfg: &Value,
    msg: &Value,
) -> anyhow::Result<reqwest::blocking::Request> {
    anyhow::ensure!(
        enabled() && validate(cfg).is_ok(),
        "SMS delivery unavailable"
    );
    let tag = match text(msg, "Severity") {
        "critical" => "[Traceway CRITICAL]",
        "warning" => "[Traceway WARNING]",
        _ => "[Traceway]",
    };
    let subject = text(msg, "Subject");
    let mut body = if subject.len() > 110 {
        format!("{tag} {}…", &subject[..subject.floor_char_boundary(109)])
    } else {
        format!("{tag} {subject}")
    };
    if !text(msg, "URL").is_empty() {
        body.push_str(" Ack: ");
        body.push_str(text(msg, "URL"))
    }
    let mut fields = vec![("To", text(cfg, "phoneNumber").to_string()), ("Body", body)];
    if let Ok(sid) = env::var("TWILIO_MESSAGING_SERVICE_SID")
        && !sid.is_empty()
    {
        fields.push(("MessagingServiceSid", sid))
    } else {
        fields.push(("From", env::var("TWILIO_FROM_NUMBER")?))
    }
    let sid = env::var("TWILIO_ACCOUNT_SID")?;
    let mut url = url::Url::parse("https://api.twilio.com")?;
    url.path_segments_mut()
        .unwrap()
        .extend(["2010-04-01", "Accounts", &sid, "Messages.json"]);
    Ok(client
        .post(url)
        .basic_auth(sid, Some(env::var("TWILIO_AUTH_TOKEN")?))
        .form(&fields)
        .build()?)
}
