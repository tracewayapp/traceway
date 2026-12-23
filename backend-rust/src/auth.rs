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
#[derive(Clone)]
pub struct Identity {
    pub id: i64,
    pub email: String,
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
static TOUCHES: std::sync::OnceLock<std::sync::mpsc::SyncSender<(String, DateTime<Utc>)>> =
    std::sync::OnceLock::new();

// Recording when a token was last used must never slow down or fail the request.
pub fn start_touches(app: &Arc<App>) {
    let (send, touches) = std::sync::mpsc::sync_channel::<(String, DateTime<Utc>)>(1024);
    let app = Arc::downgrade(app);
    std::thread::spawn(move || {
        for (id, at) in touches {
            let Some(app) = app.upgrade() else { break };
            let touch = || {
                app.db()
                    .map_err(|e| anyhow::anyhow!("{e:?}"))
                    .and_then(|db| {
                        db.execute(
                            "UPDATE personal_access_tokens SET last_used_at=? WHERE id=?",
                            params![stamp(at), id],
                        )
                        .map_err(Into::into)
                    })
            };
            if let Some(Err(e)) = crate::unwind::tick(touch) {
                monitoring::capture(format!("failed to record personal access token use: {e}"));
            }
        }
    });
    let _ = TOUCHES.set(send);
}

fn touch_due(used: Option<&str>, at: DateTime<Utc>) -> bool {
    used.and_then(|u| u.replace(' ', "T").parse::<DateTime<Utc>>().ok())
        .is_none_or(|u| at - u >= chrono::Duration::minutes(1))
}

fn touch(id: &str, used: Option<&str>) {
    let at = Utc::now();
    if touch_due(used, at)
        && let Some(send) = TOUCHES.get()
    {
        let _ = send.try_send((id.to_owned(), at));
    }
}

pub fn identity(app: &App, token: &str) -> Result<Identity> {
    let unauthorized = || err(401, "");
    let user = if token.starts_with("twp_") || token.starts_with("tww_") {
        let db = app.read()?;
        let (pat, used): (Identity, Option<String>) = db.query_row("SELECT p.user_id,u.email,p.id,p.scope,p.last_used_at FROM personal_access_tokens p JOIN users u ON u.id=p.user_id WHERE p.token_hash=? AND p.revoked=false AND (p.expires_at IS NULL OR p.expires_at>?)",
            params![hash(token),now()],|r|Ok((Identity{id:r.get(0)?,email:r.get(1)?,kind:"pat",reference:r.get(2)?,scope:r.get(3)?},r.get(4)?))).optional()?.ok_or_else(unauthorized)?;
        touch(&pat.reference, used.as_deref());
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
            email: claims.email,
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
pub const AGENT_FORBIDDEN: &str = "This endpoint is not available to personal access tokens, the CLI, or MCP clients. Use the Traceway dashboard.";
pub const AGENT_WRITES_OFF: &str = "Agent write access is turned off for this organization. An organization admin can turn it on in Settings > Agent Access.";
pub const OTHER_ORGANIZATION: &str =
    "projectId must belong to the organization in the request path";
pub const SCOPE_REQUIRED: &str = "This credential is read-only. Writes need a write token: create one in the dashboard, or log in with traceway-write.";

pub fn policy(c: &Call) -> Option<(&'static str, &'static str)> {
    static POLICY: std::sync::LazyLock<HashMap<&str, (&str, &str)>> =
        std::sync::LazyLock::new(|| {
            include_str!("app_routes.txt")
                .lines()
                .map(|line| {
                    let (access, route) = line.split_once(' ').unwrap();
                    (route, access.split_once('/').unwrap())
                })
                .collect()
        });
    let template = routes::pattern(&c.method, &format!("/{}", c.path))?;
    POLICY
        .get(format!("{} /api{template}", c.method).as_str())
        .copied()
}

pub fn guard(app: &App, c: &mut Call, (scope, role): (&str, &str)) -> Result<()> {
    let user = identity(app, &c.token)?;
    let agent = user.kind != "session";
    let write = agent && scope == "Write";
    if agent && scope == "Dashboard" {
        return Err(err(403, AGENT_FORBIDDEN));
    }
    if write && user.scope != "traceway:write" {
        return Err(err(403, SCOPE_REQUIRED));
    }
    if write || matches!(role, "Project" | "Write") {
        let project = account::access(app, c, user.id).map_err(|e| match (write, e.0) {
            (true, 400) => err(400, "projectId is required"),
            (true, 403) => err(403, "You do not have access to this project"),
            _ => e,
        })?;
        c.project = Some(project);
    }
    c.user = Some(user);
    c.audit = write;
    let user = c.user()?;
    if write {
        let p = c.project.as_ref().ok_or_else(invalid)?;
        if c.path.starts_with("organizations/")
            && c.path.split('/').nth(1).and_then(|id| id.parse().ok()) != Some(p.org)
        {
            return Err(err(403, OTHER_ORGANIZATION));
        }
        if !app.read()?.query_row(
            "SELECT agent_write_enabled FROM organizations WHERE id=?",
            [p.org],
            |r| r.get::<_, bool>(0),
        )? {
            return Err(err(403, AGENT_WRITES_OFF));
        }
    }
    if role == "Write" && c.project.as_ref().is_some_and(|p| p.readonly) {
        return Err(err(
            403,
            "Your role in this project is read-only, so write operations are not permitted. An organization owner or admin can change it in Settings > Team Members.",
        ));
    }
    if matches!(role, "Admin" | "Organization") {
        let org = c
            .path
            .split('/')
            .nth(1)
            .and_then(|v| v.parse().ok())
            .ok_or_else(|| err(400, "Invalid organization ID"))?;
        let member = members::role(&*app.read()?, org, user.id)?;
        if role == "Admin" && !matches!(member.as_deref(), Some("owner" | "admin")) {
            return Err(err(403, "Admin or owner access required"));
        }
        if role == "Organization" && member.is_none() {
            return Err(err(403, "Organization membership required"));
        }
    }
    Ok(())
}

pub fn audit(app: &App, c: &Call, status: u16) -> Result<()> {
    let p = c.project.as_ref().ok_or_else(invalid)?;
    let path = format!("/api/{}", c.path);
    let route = format!(
        "/api{}",
        routes::pattern(&c.method, &path[4..]).ok_or_else(invalid)?
    );
    record_agent_write(
        app,
        c.user()?,
        (p.org, &p.id),
        (&c.method, &route, &path),
        status,
    )
}
pub fn record_agent_write(
    app: &App,
    user: &Identity,
    (org, project): (i64, &str),
    (method, route, path): (&str, &str, &str),
    status: u16,
) -> Result<()> {
    app.db()?.execute("INSERT INTO agent_write_events(id,organization_id,project_id,user_id,credential_kind,credential_ref,method,route,path,status_code,created_at)
        VALUES(?,?,?,?,?,?,?,?,?,?,?)",params![Uuid::new_v4().to_string(),org,project,user.id,user.kind,user.reference,method,route,path,status,now()])?;
    Ok(())
}
pub fn sign_token(
    app: &App,
    id: i64,
    email: &str,
    scope: &str,
    cid: &str,
    ttl: i64,
) -> Result<String> {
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
    encode(
        &Header::default(),
        &claims,
        &EncodingKey::from_secret(app.secret.as_bytes()),
    )
    .map_err(internal)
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
    let token = sign_token(app, id, email, scope, cid, ttl)?;
    if scope.is_empty() {
        return Ok(json!({"access_token":token}));
    }
    let refresh = opaque("twr_");
    db.execute("INSERT INTO refresh_tokens(token_hash,family_id,user_id,client_id,scope,expires_at,created_at) VALUES (?,?,?,?,?,?,?)",
        params![hash(&refresh),family,id,cid,scope,stamp(Utc::now()+chrono::Duration::days(90)),now()])?;
    Ok(
        json!({"access_token":token,"refresh_token":refresh,"token_type":"Bearer","expires_in":ttl,"email":email,"scope":scope}),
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
    captcha_token: String,
}

const TURNSTILE_URL: &str = "https://challenges.cloudflare.com/turnstile/v0/siteverify";

fn captcha_request(
    client: &reqwest::blocking::Client,
    secret: &str,
    token: &str,
    ip: IpAddr,
) -> reqwest::Result<reqwest::blocking::Request> {
    let ip = ip.to_string();
    client
        .post(TURNSTILE_URL)
        .form(&[("secret", secret), ("response", token), ("remoteip", &ip)])
        .build()
}

pub(crate) fn verify_captcha(secret: &str, token: &str, ip: IpAddr) -> Result<()> {
    if token.is_empty() {
        return Err(err(400, "captcha verification required"));
    }
    let failed = || err(400, "captcha verification failed");
    let client = egress::builder()
        .timeout(Duration::from_secs(10))
        .build()
        .map_err(internal)?;
    let request = captcha_request(&client, secret, token, ip).map_err(|_| failed())?;
    let verdict: Value = client
        .execute(request)
        .and_then(|r| r.json())
        .map_err(|_| failed())?;
    if verdict["success"] != true {
        return Err(failed());
    }
    Ok(())
}

fn may_register(db: &Connection, email: &str) -> Result<()> {
    if !cloud_mode()
        && db
            .prepare_cached("SELECT 1 FROM organizations")?
            .exists([])?
    {
        return Err(err(
            409,
            "You already have an Organization registered. Please use login.",
        ));
    }
    if db
        .prepare_cached("SELECT 1 FROM users WHERE email=?")?
        .exists([email])?
    {
        return Err(err(409, "Email already exists"));
    }
    Ok(())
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
    if register
        && (input.name.is_empty()
            || input.organization_name.is_empty()
            || input.timezone.is_empty()
            || input.password.chars().count() < 8)
    {
        return Err(bad());
    }
    if register
        && let Some(secret) = env::var("TURNSTILE_SECRET_KEY")
            .ok()
            .filter(|s| !s.is_empty())
    {
        verify_captcha(&secret, &input.captcha_token, c.ip)?;
    }
    // bcrypt takes a quarter of a second and PostgreSQL has one writing session, so the password is
    // dealt with before that is taken.
    let (known, password) = if register {
        may_register(&*app.read()?, &input.email)?;
        if input.password.len() > 72 {
            return Err(bad());
        }
        (0, bcrypt::hash(&input.password, 12).map_err(internal)?)
    } else {
        let (id, pass): (i64, String) = app
            .read()?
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
        (id, String::new())
    };
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let mut scope = "";
    let id = if register {
        may_register(&tx, &input.email)?;
        let created_at = Utc::now();
        let created_at_str = stamp(created_at);
        tx.execute(
            "INSERT INTO users(email,name,password,created_at) VALUES (?,?,?,?)",
            params![input.email, input.name, password, created_at_str],
        )?;
        let id = tx.last_insert_rowid();
        tx.execute(
            "INSERT INTO organizations(name,timezone,created_at) VALUES (?,?,?)",
            params![input.organization_name, input.timezone, created_at_str],
        )?;
        let org = tx.last_insert_rowid();
        tx.execute("INSERT INTO organization_users(user_id,organization_id,role,created_at) VALUES (?,?,'owner',?)",params![id,org,created_at_str])?;
        ext::organization_created(
            &tx,
            ext::CreatedOrg {
                id: org,
                name: input.organization_name.clone(),
                timezone: input.timezone.clone(),
                created_at,
            },
            ext::CreatedUser {
                id,
                email: input.email.clone(),
                name: input.name.clone(),
            },
            &c.cookies,
        )?;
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
        scope = &input.scope;
        known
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
    let mut result = account::bundle(&tx, id, &c.base)?;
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
    crate::go_json::order(
        &mut result,
        &["token", "refreshToken", "expiresIn", "user", "project"],
    );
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
        c.no_store(true);
        parameters(c)?
    };
    if c.path != "auth/logout" && get(&req, "grant_type") == "authorization_code" {
        return oauth::redeem(app, c, &req);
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
    let (id,email,cid,scope,family,revoked,live):(i64,String,String,String,String,bool,i64)=tx.query_row(
        "SELECT t.user_id,u.email,t.client_id,t.scope,t.family_id,t.revoked,CASE WHEN t.expires_at>? THEN 1 ELSE 0 END FROM refresh_tokens t JOIN users u ON u.id=t.user_id WHERE token_hash=?",
        params![now(),digest],|r|Ok((r.get(0)?,r.get(1)?,r.get(2)?,r.get(3)?,r.get(4)?,r.get(5)?,r.get(6)?))).optional()?.ok_or_else(bad)?;
    if !revoked && live == 0 {
        return Err(bad());
    }
    let mut cache = app.rotations.guard();
    cache.retain(|_, (when, _)| when.elapsed() < Duration::from_secs(30));
    // The conditional update is what keeps two replicas from rotating the same token.
    let replay = revoked
        || tx.execute(
            "UPDATE refresh_tokens SET used=true,used_at=? WHERE token_hash=? AND used=false AND revoked=false",
            params![now(), digest],
        )? == 0;
    if replay {
        let used_at: Option<String> = tx
            .query_row(
                "SELECT used_at FROM refresh_tokens WHERE token_hash=? AND revoked=false",
                [&digest],
                |r| r.get(0),
            )
            .optional()?
            .flatten();
        if used_at
            .and_then(|t| date(&display_date(t)).ok())
            .is_some_and(|d| Utc::now() - d <= chrono::Duration::seconds(30))
        {
            return cache
                .get(&digest)
                .map(|(_, value)| value.clone())
                .ok_or_else(bad);
        }
        tx.execute(
            "UPDATE refresh_tokens SET revoked=true WHERE family_id=?",
            [&family],
        )?;
        tx.commit()?;
        return Err(bad());
    }
    let out = issue(app, &tx, id, &email, &scope, &cid, &family)?;
    tx.commit()?;
    cache.insert(digest, (Instant::now(), out.clone()));
    Ok(out)
}

#[cfg(test)]
mod captcha_tests {
    use super::*;

    #[test]
    fn token_use_is_recorded_at_most_once_a_minute() {
        let at: DateTime<Utc> = "2026-01-01T00:01:00Z".parse().unwrap();
        assert!(touch_due(None, at));
        assert!(touch_due(Some("2026-01-01T00:00:00Z"), at));
        assert!(touch_due(Some("2026-01-01 00:00:00+00:00"), at));
        assert!(!touch_due(Some("2026-01-01T00:00:30.5Z"), at));
        assert!(touch_due(Some("garbage"), at));
    }

    #[test]
    fn captcha_request_posts_the_siteverify_form() {
        let client = reqwest::blocking::Client::new();
        let request =
            captcha_request(&client, "s3cret", "tok en", "203.0.113.7".parse().unwrap()).unwrap();
        assert_eq!(request.method(), "POST");
        assert_eq!(request.url().as_str(), TURNSTILE_URL);
        assert_eq!(
            request.headers()["content-type"],
            "application/x-www-form-urlencoded"
        );
        let body = request.body().and_then(|b| b.as_bytes()).unwrap();
        assert_eq!(
            std::str::from_utf8(body).unwrap(),
            "secret=s3cret&response=tok+en&remoteip=203.0.113.7"
        );
    }

    #[test]
    fn missing_captcha_token_is_refused_without_a_request() {
        let e = verify_captcha("s3cret", "", "127.0.0.1".parse().unwrap()).unwrap_err();
        assert_eq!((e.0, e.1.as_str()), (400, "captcha verification required"));
    }
}
