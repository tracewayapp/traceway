use super::*;
use plan::field;
#[cfg(feature = "pgch")]
use remote::Row;
#[cfg(not(feature = "pgch"))]
use rusqlite::Row;
fn valid_mail(value: &str) -> Result<()> {
    if value.parse::<lettre::Address>().is_err() || !value.contains('.') {
        return Err(invalid());
    }
    Ok(())
}
fn password(req: &Value) -> Result<String> {
    let raw = field(req, "password");
    if raw.len() > 72 || raw.chars().count() < 8 {
        return Err(invalid());
    }
    bcrypt::hash(raw, 12).map_err(internal)
}
fn deliver(email: &str, msg: Value) {
    let cfg = json!({"recipients":[email]});
    std::thread::spawn(move || {
        if let Err(e) = monitor::mail::send(&cfg, &msg) {
            monitoring::log(&format!("Failed to send email: {e}"))
        }
    });
}
pub fn reset(app: &App, c: &Call) -> Result {
    if c.path == "forgot-password" {
        let req = parse(&c.body)?;
        let email = field(&req, "email");
        valid_mail(email)?;
        let token = Uuid::new_v4().to_string();
        let t = Utc::now();
        let changed=app.db()?.execute("UPDATE users SET password_reset_token=?,password_reset_expires_at=?,password_reset_requested_at=? WHERE email=? AND (password_reset_requested_at IS NULL OR password_reset_requested_at<=?)",params![token,stamp(t+chrono::Duration::hours(1)),stamp(t),email,stamp(t-chrono::Duration::hours(1))])?;
        if changed > 0 {
            deliver(
                email,
                json!({"Subject":"Reset your Traceway password","Body":"Use the link below to reset your Traceway password. This link expires in one hour.","URL":format!("/reset-password?token={token}"),"Email":{"Template":"password_reset"}}),
            )
        }
        return Ok(
            json!({"message":"If an account exists with this email, a password reset link will be sent to it."}),
        );
    }
    let key = c.path.strip_prefix("password-reset/").ok_or_else(invalid)?;
    if c.method == "GET" {
        let email=app.read()?.query_row("SELECT email FROM users WHERE password_reset_token=? AND password_reset_expires_at>?",params![key,now()],|r|r.get::<_,String>(0)).optional()?;
        return Ok(match email {
            Some(email) => json!({"valid":true,"email":email}),
            None => json!({"valid":false}),
        });
    }
    let hash = password(&parse(&c.body)?)?;
    if app.db()?.execute("UPDATE users SET password=?,password_reset_token=NULL,password_reset_expires_at=NULL,password_reset_requested_at=NULL WHERE password_reset_token=? AND password_reset_expires_at>?",params![hash,key,now()])?==0{return Err(err(400,"Invalid or expired reset token"))}
    Ok(json!({"message":"Password has been reset successfully"}))
}
const SELECT: &str = "SELECT i.id,i.organization_id,i.email,i.role,i.invited_by,i.status,i.expires_at,i.created_at,u.name,o.name FROM invitations i JOIN users u ON u.id=i.invited_by JOIN organizations o ON o.id=i.organization_id";
fn invitation(r: &Row) -> rusqlite::Result<Value> {
    Ok(
        json!({"id":r.get::<_,i64>(0)?,"organizationId":r.get::<_,i64>(1)?,"email":r.get::<_,String>(2)?,"role":r.get::<_,String>(3)?,"invitedBy":r.get::<_,i64>(4)?,"inviterName":r.get::<_,String>(8)?,"status":r.get::<_,String>(5)?,"expiresAt":display_date(r.get(6)?),"createdAt":display_date(r.get(7)?),"organizationName":r.get::<_,String>(9)?}),
    )
}
pub fn pending(db: &Connection, org: i64) -> Result {
    let mut items = db
        .prepare(&format!(
            "{SELECT} WHERE i.organization_id=? AND i.status='pending' ORDER BY i.created_at DESC"
        ))?
        .query_map([org], invitation)?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    for item in &mut items {
        item.as_object_mut()
            .unwrap()
            .shift_remove("organizationName");
    }
    Ok(Value::Array(items))
}
fn invitable(db: &Connection, org: i64, email: &str) -> Result<()> {
    if db.prepare("SELECT 1 FROM organization_users m JOIN users u ON m.user_id=u.id WHERE m.organization_id=? AND lower(u.email)=lower(?)")?.exists(params![org,email])?{return Err(err(409,"User is already a member of this organization"))}
    if db
        .prepare(
            "SELECT 1 FROM invitations WHERE organization_id=? AND email=? AND status='pending'",
        )?
        .exists(params![org, email])?
    {
        return Err(err(409, "User already has a pending invitation"));
    }
    let count=db.query_row("SELECT (SELECT count(*) FROM organization_users WHERE organization_id=?)+(SELECT count(*) FROM invitations WHERE organization_id=? AND status='pending')",[org,org],|r|r.get::<_,i64>(0))?;
    if count >= 10 {
        return Err(err(
            409,
            "Organization has reached the maximum number of members",
        ));
    }
    Ok(())
}
fn invitee(body: &[u8]) -> Result<(String, String)> {
    let req = parse(body)?;
    let (email, role) = (field(&req, "email"), field(&req, "role"));
    valid_mail(email)?;
    if !matches!(role, "user" | "admin" | "readonly") {
        return Err(invalid());
    }
    Ok((email.into(), role.into()))
}
fn administers(db: &Connection, org: i64, user: i64) -> Result<()> {
    if !matches!(
        members::role(db, org, user)?.as_deref(),
        Some("owner" | "admin")
    ) {
        return Err(err(403, "Admin or owner access required"));
    }
    Ok(())
}
pub fn admin(app: &App, c: &Call, user: i64) -> Result<Response> {
    let parts = c.path.split('/').collect::<Vec<_>>();
    let org = parts[1].parse::<i64>().map_err(|_| invalid())?;
    let invited = (c.method == "POST").then(|| invitee(&c.body)).transpose()?;
    if let Some((email, _)) = &invited
        && companion::get().is_some()
    {
        {
            let db = app.read()?;
            administers(&db, org, user)?;
            invitable(&db, org, email)?;
        }
        companion::limit("member", org, 0)?;
    }
    let mut db = app.db()?;
    let tx = db.transaction()?;
    administers(&tx, org, user)?;
    match (c.method.as_str(), &parts[3..]) {
        ("GET", []) => Ok(Json(pending(&tx, org)?).into_response()),
        ("DELETE", [id]) => {
            let key = id
                .parse::<i64>()
                .map_err(|_| err(400, "Invalid invitation ID"))?;
            let (owner, status) = tx
                .query_row(
                    "SELECT organization_id,status FROM invitations WHERE id=?",
                    [key],
                    |r| Ok((r.get::<_, i64>(0)?, r.get::<_, String>(1)?)),
                )
                .optional()?
                .ok_or(err(404, "Invitation not found"))?;
            if owner != org {
                return Err(err(403, "Access denied"));
            }
            if status != "pending"
                || tx.execute(
                    "DELETE FROM invitations WHERE id=? AND status='pending'",
                    [key],
                )? == 0
            {
                return Err(err(
                    409,
                    "The invitation has already been accepted. Remove the member instead.",
                ));
            }
            tx.commit()?;
            Ok(Json(json!({"message":"Invitation revoked"})).into_response())
        }
        ("POST", []) => {
            let (email, role) = invited.as_ref().ok_or_else(invalid)?;
            invitable(&tx, org, email)?;
            let token = Uuid::new_v4().to_string();
            tx.execute("INSERT INTO invitations(organization_id,email,role,token,invited_by,status,expires_at,created_at) VALUES(?,?,?,?,?,'pending',?,?)",params![org,email,role,token,user,stamp(Utc::now()+chrono::Duration::days(7)),now()])?;
            let (name, inviter) = tx.query_row(
                "SELECT o.name,u.name FROM organizations o JOIN users u ON u.id=? WHERE o.id=?",
                [user, org],
                |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?)),
            )?;
            tx.commit()?;
            deliver(
                email,
                json!({"Subject":format!("You've been invited to join {name} on Traceway"),"Body":format!("{inviter} has invited you to join {name} on Traceway. This invitation expires in 7 days."),"URL":format!("/accept-invitation?token={token}"),"Email":{"Template":"invitation","OrgName":name,"InviterName":inviter}}),
            );
            Ok((
                StatusCode::CREATED,
                Json(json!({"message":"Invitation sent"})),
            )
                .into_response())
        }
        _ => Err(err(404, "")),
    }
}
pub fn accept(app: &App, c: &Call) -> Result<Response> {
    let parts = c.path.split('/').collect::<Vec<_>>();
    let (mine, key, existing) = match (c.method.as_str(), parts.as_slice()) {
        ("GET", ["invitations", key]) | ("POST", ["invitations", key, "accept"]) => {
            (false, *key, false)
        }
        ("POST", ["invitations", key, "accept-existing"]) => (false, *key, true),
        ("GET", ["me", "invitations"]) => (true, "", true),
        ("POST", ["me", "invitations", key, "accept"]) => (true, *key, true),
        _ => return Err(err(404, "")),
    };
    let mut user = if existing { c.user()?.id } else { 0 };
    let signup = if c.method == "POST" && !existing {
        let req: Value = parse(&c.body)?;
        if !req["name"].as_str().is_some_and(|s| !s.is_empty())
            || !req["password"]
                .as_str()
                .is_some_and(|s| s.chars().count() >= 8)
        {
            return Err(invalid());
        }
        req
    } else {
        Value::Null
    };
    let id = if mine && !key.is_empty() {
        key.parse::<i64>()
            .map_err(|_| err(400, "Invalid invitation ID"))?
    } else {
        0
    };
    // Hashed before the writing session is taken, and only for an invitation there is.
    let hash = if !signup.is_null()
        && app
            .read()?
            .prepare("SELECT 1 FROM invitations WHERE token=? AND status='pending'")?
            .exists([key])?
    {
        Some(password(&signup))
    } else {
        None
    };
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let (email, verified) = if existing {
        let found = tx
            .query_row(
                "SELECT email,email_verified_at IS NOT NULL FROM users WHERE id=?",
                [user],
                |r| Ok((r.get::<_, String>(0)?, r.get::<_, bool>(1)?)),
            )
            .optional()?;
        match found {
            Some(found) => found,
            None if mine => return Err(err(401, "")),
            None => return Err(rusqlite::Error::QueryReturnedNoRows.into()),
        }
    } else {
        (String::new(), false)
    };
    if key.is_empty() && mine && c.method == "GET" {
        let mut items = vec![];
        if verified {
            items=tx.prepare(&format!("{SELECT} WHERE lower(i.email)=lower(?) AND i.status='pending' AND i.expires_at>? ORDER BY i.created_at DESC"))?.query_map(params![email,now()],invitation)?.collect::<rusqlite::Result<Vec<_>>>()?;
            for item in &mut items {
                item.as_object_mut()
                    .unwrap()
                    .retain(|k, _| !matches!(k.as_str(), "status" | "email" | "invitedBy"));
                crate::go_json::order(
                    item,
                    &[
                        "id",
                        "organizationId",
                        "organizationName",
                        "inviterName",
                        "role",
                        "expiresAt",
                        "createdAt",
                    ],
                );
            }
        }
        return Ok(Json(json!({"canCreateOrganization":cloud_mode()||!tx.prepare("SELECT 1 FROM organizations")?.exists([])?,"invitations":items})).into_response());
    }
    let missing = || err(404, "Invitation not found");
    let v = if mine {
        tx.query_row(&format!("{SELECT} WHERE i.id=?"), [id], invitation)
    } else {
        tx.query_row(&format!("{SELECT} WHERE i.token=?"), [key], invitation)
    }
    .optional()?
    .ok_or_else(missing)?;
    let recipient = field(&v, "email");
    if mine && (!verified || !email.eq_ignore_ascii_case(recipient)) {
        return Err(missing());
    }
    if v["status"] != "pending" {
        return Err(err(410, "Invitation has already been used or expired"));
    }
    if date(field(&v, "expiresAt"))? <= Utc::now() {
        return Err(err(410, "Invitation has expired"));
    }
    let exists = tx
        .prepare("SELECT 1 FROM users WHERE email=?")?
        .exists([recipient])?;
    if c.method == "GET" {
        return Ok(Json(json!({"email":recipient,"organizationName":v["organizationName"],"inviterName":v["inviterName"],"existsAsUser":exists,"role":v["role"]})).into_response());
    }
    if existing {
        if !email.eq_ignore_ascii_case(recipient) {
            return Err(err(
                403,
                "This invitation was sent to a different email address. Please log in before trying to Accept the invitation.",
            ));
        }
    } else {
        if exists {
            return Err(err(
                409,
                "User already exists. Please log in and accept the invitation.",
            ));
        }
        let name = field(&signup, "name");
        let hash = hash.ok_or_else(missing)??;
        user=tx.query_row("INSERT INTO users(name,email,password,created_at,email_verified_at) VALUES(?,?,?,?,?) RETURNING id",params![name,recipient,hash,now(),now()],|r|r.get(0))?;
    }
    let org = v["organizationId"].as_i64().ok_or_else(invalid)?;
    if members::role(&tx, org, user)?.is_some() {
        return Err(err(409, "You are already a member of this organization"));
    }
    if tx.execute(
        "UPDATE invitations SET status='accepted',accepted_at=? WHERE id=? AND status='pending'",
        params![now(), v["id"].as_i64()],
    )? != 1
    {
        return Err(err(410, "Invitation has already been used or revoked"));
    }
    tx.execute(
        "INSERT INTO organization_users(organization_id,user_id,role,created_at) VALUES(?,?,?,?)",
        params![org, user, field(&v, "role"), now()],
    )?;
    let b = account::bundle(&tx, user, &c.base)?;
    let response = if mine {
        json!({"organizationId":org,"organizations":b["organizations"],"projects":b["projects"]})
    } else if existing {
        json!({"message":"You have joined the organization","projects":b["projects"]})
    } else {
        let jwt = auth::issue(app, &tx, user, recipient, "", "", "")?;
        json!({"token":jwt["access_token"],"user":b["user"],"projects":b["projects"],"organizations":null})
    };
    tx.commit()?;
    Ok((
        if existing {
            StatusCode::OK
        } else {
            StatusCode::CREATED
        },
        Json(response),
    )
        .into_response())
}
