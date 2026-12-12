use super::*;
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use jsonwebtoken::{DecodingKey, EncodingKey, Header, Validation, decode, encode};
use serde::Serialize;

#[derive(Serialize, Deserialize)]
struct Claims {
    #[serde(rename = "userId")]
    id: i64,
    email: String,
    exp: i64,
    iat: i64,
    nbf: i64,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    scope: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    cid: String,
}
pub struct Identity {
    pub id: i64,
    pub kind: &'static str,
    pub reference: String,
    pub scope: String,
}
pub fn opaque(prefix: &str) -> String {
    format!(
        "{prefix}{}",
        URL_SAFE_NO_PAD.encode([*Uuid::new_v4().as_bytes(), *Uuid::new_v4().as_bytes()].concat())
    )
}
pub fn hash(s: &str) -> String {
    hex::encode(Sha256::digest(s))
}
pub fn identity(app: &App, token: &str) -> Result<Identity> {
    let unauthorized = || err(401, "");
    let user = if token.starts_with("twp_") || token.starts_with("tww_") {
        let db = app.db()?;
        let pat=db.query_row("SELECT p.user_id,p.id,p.scope FROM personal_access_tokens p JOIN users u ON u.id=p.user_id WHERE p.token_hash=? AND p.revoked=false AND (p.expires_at IS NULL OR p.expires_at>?)",
            params![hash(token),now()],|r|Ok(Identity{id:r.get(0)?,kind:"pat",reference:r.get(1)?,scope:r.get(2)?})).optional()?.ok_or_else(unauthorized)?;
        let t = Utc::now();
        db.execute("UPDATE personal_access_tokens SET last_used_at=? WHERE id=? AND (last_used_at IS NULL OR last_used_at<?)",params![stamp(t),pat.reference,stamp(t-chrono::Duration::minutes(1))])?;
        pat
    } else {
        let mut options = Validation::default();
        options.leeway = 0;
        options.validate_nbf = true;
        let mut claims = decode::<Claims>(
            token,
            &DecodingKey::from_secret(app.secret.as_bytes()),
            &options,
        )
        .map_err(|_| unauthorized())?
        .claims;
        if claims.exp <= Utc::now().timestamp() {
            return Err(unauthorized());
        }
        if claims.scope.is_empty() && claims.exp.saturating_sub(claims.iat) <= 3600 {
            claims.scope = "traceway:read".into()
        }
        Identity {
            id: claims.id,
            kind: if claims.scope.is_empty() {
                "session"
            } else {
                "oauth"
            },
            reference: claims.cid,
            scope: claims.scope,
        }
    };
    Ok(user)
}
pub fn authenticate(app: &App, c: &Call) -> Result<Identity> {
    let user = identity(app, &c.token)?;
    if user.kind != "session" {
        if monitor::status::read(c) || overview::org_path(c) {
            return Ok(user);
        }
        if let Some(write) = monitor::route(c).map(|r| r.3).or_else(|| {
            documents::agent(c)
                .or_else(|| sdk::agent(c))
                .or_else(|| slo::agent(c))
                .or_else(|| monitor::paging::agent(c))
                .map(|r| r.1)
        }) {
            if !write || user.scope == "traceway:write" {
                return Ok(user);
            }
            return Err(err(
                403,
                "This credential is read-only. Writes need a write token: create one in the dashboard, or log in with traceway-write.",
            ));
        }
        match (c.method.as_str(), c.path.as_str()) {
            (
                "GET",
                "projects"
                | "personal-access-tokens"
                | "metrics/discover"
                | "dashboard"
                | "dashboard/overview"
                | "metrics/application"
                | "metrics/stats"
                | "metrics/server"
                | "metrics/discover/tags"
                | "metrics/discover/instances"
                | "endpoints/slow",
            )
            | (
                "POST",
                "logs" | "metrics/query" | "endpoints/grouped" | "tasks/grouped" | "spans/search",
            ) => {}
            ("GET" | "POST", p) if query::route(p).is_some() => {}
            ("GET", p) if members::is_list(p) => {}
            _ if details::read(c) || ai::read(c) || profiles::agent(c) => {}
            ("POST", p) if issues::read_path(p) => {}
            ("GET", p) if p.starts_with("spans/traces/") || p.starts_with("otel/spans/") => {}
            (
                "POST",
                "endpoints/slow"
                | "personal-access-tokens"
                | "exception-stack-traces/archive"
                | "exception-stack-traces/unarchive",
            ) => {
                if user.scope == "traceway:write" {
                    return Ok(user);
                }
                return Err(err(
                    403,
                    "This credential is read-only. Writes need a write token: create one in the dashboard, or log in with traceway-write.",
                ));
            }
            _ => {
                return Err(err(
                    403,
                    "This endpoint is not available to personal access tokens, the CLI, or MCP clients. Use the Traceway dashboard.",
                ));
            }
        }
    }
    Ok(user)
}
pub fn issue(
    app: &App,
    db: &Connection,
    id: i64,
    email: &str,
    scope: &str,
    cid: &str,
    family: &str,
) -> Result {
    let ttl = if scope.is_empty() { 604800 } else { 900 };
    let t = Utc::now().timestamp();
    let claims = Claims {
        id,
        email: email.into(),
        scope: scope.into(),
        cid: cid.into(),
        iat: t,
        nbf: t,
        exp: t + ttl,
    };
    let token = encode(
        &Header::default(),
        &claims,
        &EncodingKey::from_secret(app.secret.as_bytes()),
    )
    .map_err(internal)?;
    if scope.is_empty() {
        return Ok(json!({"access_token":token}));
    }
    let refresh = opaque("twr_");
    db.execute("INSERT INTO refresh_tokens(token_hash,family_id,user_id,client_id,scope,expires_at,created_at) VALUES (?,?,?,?,?,?,?)",
        params![hash(&refresh),family,id,cid,scope,stamp(Utc::now()+chrono::Duration::days(90)),now()])?;
    Ok(
        json!({"access_token":token,"refresh_token":refresh,"token_type":"Bearer","expires_in":ttl,"scope":scope,"email":email}),
    )
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Login {
    email: String,
    password: String,
    scope: String,
    name: String,
    organization_name: String,
    timezone: String,
    project_name: String,
    framework: String,
}

pub fn login(app: &App, c: &Call) -> Result {
    let register = c.path == "register";
    let bad = || {
        if register {
            invalid()
        } else {
            err(401, "Invalid email or password")
        }
    };
    let input: Login = parse(&c.body).map_err(|_| bad())?;
    if !input.email.split_once('@').is_some_and(|(local, domain)| {
        !local.is_empty() && domain.contains('.') && !domain.contains('@')
    }) || input.email.contains(char::is_whitespace)
        || input.password.is_empty()
    {
        return Err(bad());
    }
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let mut scope = "";
    let id = if register {
        if input.name.is_empty()
            || input.organization_name.is_empty()
            || input.timezone.is_empty()
            || input.password.chars().count() < 8
        {
            return Err(bad());
        }
        if tx
            .prepare_cached("SELECT 1 FROM organizations")?
            .exists([])?
        {
            return Err(err(
                409,
                "You already have an Organization registered. Please use login.",
            ));
        }
        if tx
            .prepare_cached("SELECT 1 FROM users WHERE email=?")?
            .exists([&input.email])?
        {
            return Err(err(409, "Email already exists"));
        }
        if input.password.len() > 72 {
            return Err(bad());
        }
        let password = bcrypt::hash(&input.password, 12).map_err(internal)?;
        tx.execute(
            "INSERT INTO users(email,name,password,created_at) VALUES (?,?,?,?)",
            params![input.email, input.name, password, now()],
        )?;
        let id = tx.last_insert_rowid();
        tx.execute(
            "INSERT INTO organizations(name,timezone,created_at) VALUES (?,?,?)",
            params![input.organization_name, input.timezone, now()],
        )?;
        let org = tx.last_insert_rowid();
        tx.execute("INSERT INTO organization_users(user_id,organization_id,role,created_at) VALUES (?,?,'owner',?)",params![id,org,now()])?;
        if input.project_name.is_empty() != input.framework.is_empty() {
            return Err(err(
                400,
                "projectName and framework must be provided together",
            ));
        }
        if !input.project_name.is_empty() {
            account::insert_project(&tx, org, &input.project_name, &input.framework, id, 400)?;
        }
        id
    } else {
        let (id, pass): (i64, String) = tx
            .query_row(
                "SELECT id,password FROM users WHERE email=?",
                [&input.email],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?
            .ok_or_else(bad)?;
        if input.password.len() > 72 || !bcrypt::verify(&input.password, &pass).unwrap_or(false) {
            return Err(bad());
        }
        scope = &input.scope;
        id
    };
    let cid = match scope {
        "" => "",
        "traceway:read" => "traceway-cli",
        "traceway:write" => "traceway-cli-write",
        _ => return Err(err(400, "Unknown scope")),
    };
    let tokens = issue(
        app,
        &tx,
        id,
        &input.email,
        scope,
        cid,
        &Uuid::new_v4().to_string(),
    )?;
    let mut result = account::bundle(&tx, id, &app.url)?;
    result["token"] = tokens["access_token"].clone();
    if !scope.is_empty() {
        result["refreshToken"] = tokens["refresh_token"].clone();
        result["expiresIn"] = tokens["expires_in"].clone();
    }
    if register && !input.project_name.is_empty() {
        result["project"] = result["projects"][0].clone();
        result["project"]["role"] = json!("");
        result["project"]["healthcheckPaths"] = Value::Null;
    }
    tx.commit()?;
    Ok(result)
}

pub fn parameters(c: &Call) -> Result<Query> {
    if c.form {
        Ok(url::form_urlencoded::parse(&c.body).into_owned().collect())
    } else {
        parse(&c.body).map_err(|_| err(400, "invalid_request"))
    }
}
pub fn is_device(q: &Query) -> bool {
    matches!(
        get(q, "grant_type"),
        "device_code" | "urn:ietf:params:oauth:grant-type:device_code"
    )
}
pub fn grant(app: &App, c: &Call) -> Result {
    let req = if c.path == "auth/logout" {
        parameters(c).unwrap_or_default()
    } else {
        parameters(c)?
    };
    if c.path != "auth/logout" && get(&req, "grant_type") == "authorization_code" {
        return oauth::redeem(app, &req);
    }
    if c.path != "auth/logout" && is_device(&req) {
        return device::poll(app, get(&req, "device_code"));
    }
    let digest = hash(get(&req, "refresh_token"));
    let mut db = app.db()?;
    let tx = db.transaction()?;
    if c.path == "auth/logout" {
        tx.execute("UPDATE refresh_tokens SET revoked=true WHERE family_id IN (SELECT family_id FROM refresh_tokens WHERE token_hash=?)",[digest])?;
        tx.commit()?;
        return Ok(json!({"status":"ok"}));
    }
    if get(&req, "grant_type") != "refresh_token" {
        return Err(err(400, "unsupported_grant_type"));
    }
    let bad = || err(400, "invalid_grant");
    let (id,email,cid,scope,family,used,used_at):(i64,String,String,String,String,bool,Option<String>)=tx.query_row(
        "SELECT t.user_id,u.email,t.client_id,t.scope,t.family_id,t.used,t.used_at FROM refresh_tokens t JOIN users u ON u.id=t.user_id WHERE token_hash=? AND revoked=false AND expires_at>?",
        params![digest,now()],|r|Ok((r.get(0)?,r.get(1)?,r.get(2)?,r.get(3)?,r.get(4)?,r.get(5)?,r.get(6)?))).optional()?.ok_or_else(bad)?;
    let mut cache = app.rotations.lock().map_err(internal)?;
    cache.retain(|_, (when, _)| when.elapsed() < Duration::from_secs(30));
    if used {
        if used_at
            .and_then(|t| date(&t).ok())
            .is_some_and(|d| Utc::now() - d <= chrono::Duration::seconds(30))
        {
            return cache
                .get(&digest)
                .map(|(_, value)| value.clone())
                .ok_or_else(bad);
        }
        tx.execute(
            "UPDATE refresh_tokens SET revoked=true WHERE family_id=?",
            [family],
        )?;
        tx.commit()?;
        return Err(bad());
    }
    tx.execute(
        "UPDATE refresh_tokens SET used=true,used_at=? WHERE token_hash=?",
        params![now(), digest],
    )?;
    let out = issue(app, &tx, id, &email, &scope, &cid, &family)?;
    tx.commit()?;
    cache.insert(digest, (Instant::now(), out.clone()));
    Ok(out)
}
