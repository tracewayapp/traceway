use super::*;

struct Client {
    id: &'static str,
    name: &'static str,
    scope: &'static str,
}
fn client(id: &str) -> Result<Client> {
    let (id, name, scope) = match id {
        "" | "traceway-cli" => ("traceway-cli", "Traceway CLI", "traceway:read"),
        "traceway-cli-write" => ("traceway-cli-write", "Traceway Write CLI", "traceway:write"),
        "traceway-mcp" => ("traceway-mcp", "Traceway MCP", "traceway:read"),
        _ => return Err(err(400, "invalid_client")),
    };
    Ok(Client { id, name, scope })
}

pub fn start(app: &App, c: &Call) -> Result {
    const ALPHABET: &[u8; 32] = b"0123456789ABCDEFGHJKMNPQRSTVWXYZ";
    c.no_store(true);
    let client = client(get(&auth::parameters(c).unwrap_or_default(), "client_id"))?;
    let token = auth::opaque("");
    let mut code = Uuid::new_v4().as_bytes()[..8]
        .iter()
        .map(|b| ALPHABET[(b & 31) as usize] as char)
        .collect::<String>();
    code.insert(4, '-');
    let t = Utc::now();
    let mut db = app.db()?;
    let tx = db.transaction()?;
    tx.execute(
        "DELETE FROM device_authorizations WHERE expires_at<?",
        [stamp(t)],
    )?;
    tx.execute("INSERT INTO device_authorizations(device_code_hash,user_code,client_id,expires_at,created_at)
        VALUES(?,?,?,?,?)",params![auth::hash(&token),code,client.id,stamp(t+chrono::Duration::minutes(10)),stamp(t)])?;
    tx.commit()?;
    let uri = format!("{}/device", app.url.trim_end_matches('/'));
    Ok(
        json!({"device_code":token,"user_code":code,"verification_uri":uri,
        "verification_uri_complete":format!("{uri}?user_code={code}"),"expires_in":600,"interval":5}),
    )
}

pub fn consent(app: &App, c: &Call, user: i64) -> Result {
    let code = if c.method == "GET" {
        get(&c.query, "user_code").to_uppercase()
    } else {
        let body: Value = parse(&c.body).unwrap_or_default();
        body["user_code"]
            .as_str()
            .unwrap_or_default()
            .to_uppercase()
    };
    if code.is_empty() {
        return Err(err(400, "user_code is required"));
    }
    let db = app.db()?;
    let missing = || err(404, "not_found");
    let (cid,state,expires,created):(String,String,String,String)=db.query_row(
        "SELECT client_id,status,expires_at,created_at FROM device_authorizations WHERE user_code=?",
        [&code],|r|Ok((r.get(0)?,r.get(1)?,r.get(2)?,r.get(3)?))).optional()?.ok_or_else(missing)?;
    if date(&expires)? < Utc::now() {
        return Err(err(410, "expired"));
    }
    if c.method == "POST" {
        let approve = c.path == "device/approve";
        let status = if approve { "approved" } else { "denied" };
        if db.execute("UPDATE device_authorizations SET status=?,user_id=? WHERE user_code=? AND status='pending'",
            params![status,approve.then_some(user),code])?==0{return Err(missing())}
        return Ok(json!({"status":status}));
    }
    let client = client(&cid)?;
    Ok(
        json!({"user_code":code,"status":state,"clientName":client.name,"scope":client.scope,
        "requestedAt":display_date(created),"expiresAt":display_date(expires),
        "grantee":grantee(&db,user)?}),
    )
}

struct Pending {
    cid: String,
    status: String,
    user: Option<i64>,
    last: Option<String>,
    interval: i64,
}

pub fn poll(app: &App, token: &str) -> Result {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let t = Utc::now();
    let digest = auth::hash(token);
    let expired = || err(400, "expired_token");
    let denied = || err(400, "access_denied");
    let pending = tx
        .query_row(
            "SELECT client_id,status,user_id,last_polled_at,interval_seconds
        FROM device_authorizations WHERE device_code_hash=? AND expires_at>?",
            params![digest, stamp(t)],
            |r| {
                Ok(Pending {
                    cid: r.get(0)?,
                    status: r.get(1)?,
                    user: r.get(2)?,
                    last: r.get(3)?,
                    interval: r.get(4)?,
                })
            },
        )
        .optional()?
        .ok_or_else(expired)?;
    match pending.status.as_str() {
        "approved" => {
            let client = client(&pending.cid)?;
            let id = pending.user.ok_or_else(denied)?;
            let email: String = tx
                .query_row("SELECT email FROM users WHERE id=?", [id], |r| r.get(0))
                .optional()?
                .ok_or_else(denied)?;
            if tx.execute(
                "DELETE FROM device_authorizations WHERE device_code_hash=?",
                [digest],
            )? != 1
            {
                return Err(expired());
            }
            let result = auth::issue(
                app,
                &tx,
                id,
                &email,
                client.scope,
                client.id,
                &Uuid::new_v4().to_string(),
            )?;
            tx.commit()?;
            Ok(result)
        }
        "pending" => {
            let slow = pending
                .last
                .map(|s| date(&s))
                .transpose()?
                .is_some_and(|last| (t - last).num_seconds() < pending.interval);
            tx.execute("UPDATE device_authorizations SET interval_seconds=interval_seconds+?, last_polled_at=? WHERE device_code_hash=?",
                params![if slow{5}else{0},stamp(t),digest])?;
            tx.commit()?;
            Err(err(
                400,
                if slow {
                    "slow_down"
                } else {
                    "authorization_pending"
                },
            ))
        }
        _ => Err(denied()),
    }
}

pub fn grantee(db: &Connection, user: i64) -> Result {
    let (name, email): (String, String) =
        db.query_row("SELECT name,email FROM users WHERE id=?", [user], |r| {
            Ok((r.get(0)?, r.get(1)?))
        })?;
    let orgs=db.prepare_cached("SELECT o.id,o.name,m.role,o.agent_write_enabled,COUNT(p.id)
        FROM organization_users m JOIN organizations o ON o.id=m.organization_id
        LEFT JOIN projects p ON p.organization_id=o.id WHERE m.user_id=? GROUP BY o.id,m.role ORDER BY o.id")?
        .query_map([user],|r|Ok(json!({"id":r.get::<_,i64>(0)?,"name":r.get::<_,String>(1)?,
            "role":r.get::<_,String>(2)?,"agentWriteEnabled":r.get::<_,bool>(3)?,"projectCount":r.get::<_,u64>(4)?})))?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    Ok(json!({"name":name,"email":email,"organizations":orgs}))
}
