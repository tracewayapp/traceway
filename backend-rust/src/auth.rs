use super::*;
use crate::http::endpoint::{Access, Agent, Role, Target};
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

/// An admitted caller.
#[derive(Clone)]
pub struct Session {
    pub user: Identity,
    pub project: Option<account::Project>,
    /// The caller is an agent that may change something, which its organization can look up.
    pub agent_write: bool,
}

/// Decides whether `token` may do what `target` asks for.
pub fn admit(app: &App, token: &str, target: &Target, access: Access) -> Result<Session> {
    let user = identity(app, token)?;
    let agent = user.kind != "session";
    let agent_write = agent && access.agent == Agent::Write;
    if agent && access.agent == Agent::Forbidden {
        return Err(err(403, AGENT_FORBIDDEN));
    }
    if agent_write && user.scope != "traceway:write" {
        return Err(err(403, SCOPE_REQUIRED));
    }
    let project = target.project.as_deref();
    let project = if agent_write {
        let project = account::access(app, project, user.id);
        Some(project.map_err(|e| match e.status() {
            400 => err(400, "projectId is required"),
            403 => err(403, "You do not have access to this project"),
            _ => e,
        })?)
    } else if matches!(access.role, Role::Project | Role::ProjectWriter) {
        Some(account::access(app, project, user.id)?)
    } else {
        None
    };
    let session = Session {
        user,
        project,
        agent_write,
    };
    if let Err(refused) = check(app, &session, target, access.role) {
        if agent_write {
            record_agent_write(app, &session, target, refused.status());
        }
        return Err(refused);
    }
    Ok(session)
}

fn check(app: &App, session: &Session, target: &Target, role: Role) -> Result<()> {
    let organization = || {
        let id = target.organization.as_deref().unwrap_or_default();
        id.parse::<i64>()
            .map_err(|_| err(400, "Invalid organization ID"))
    };
    if session.agent_write
        && let Some(project) = &session.project
    {
        if target.organization.is_some() && organization().ok() != Some(project.org) {
            return Err(err(403, OTHER_ORGANIZATION));
        }
        let enabled = app.read()?.query_row(
            "SELECT agent_write_enabled FROM organizations WHERE id=?",
            [project.org],
            |r| r.get::<_, bool>(0),
        )?;
        if !enabled {
            return Err(err(403, AGENT_WRITES_OFF));
        }
    }
    match role {
        Role::User | Role::Project => Ok(()),
        Role::ProjectWriter if session.project.as_ref().is_some_and(|p| p.readonly) => {
            Err(err(403, READONLY))
        }
        Role::ProjectWriter => Ok(()),
        Role::Member | Role::Admin => {
            let member = members::role(&*app.read()?, organization()?, session.user.id)?;
            match (role, member.as_deref()) {
                (_, Some("owner" | "admin")) | (Role::Member, Some(_)) => Ok(()),
                (Role::Admin, _) => Err(err(403, "Admin or owner access required")),
                _ => Err(err(403, "Organization membership required")),
            }
        }
    }
}

const READONLY: &str = "Your role in this project is read-only, so write operations are not permitted. An organization owner or admin can change it in Settings > Team Members.";

/// Adds a change to the agent activity of its organization. Failing to does not undo the change.
pub fn record_agent_write(app: &App, session: &Session, target: &Target, status: u16) {
    let Some(project) = &session.project else {
        return;
    };
    let user = &session.user;
    let recorded = app.db().and_then(|db| {
        db.execute(
            "INSERT INTO agent_write_events(id,organization_id,project_id,user_id,credential_kind,
                credential_ref,method,route,path,status_code,created_at)
             VALUES(?,?,?,?,?,?,?,?,?,?,?)",
            params![
                Uuid::new_v4().to_string(),
                project.org,
                project.id,
                user.id,
                user.kind,
                user.reference,
                target.method,
                target.route,
                target.path,
                status,
                now()
            ],
        )?;
        Ok(())
    });
    if let Err(error) = recorded {
        monitoring::capture_error("failed to record agent write", &error.to_string());
    }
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
        assert_eq!(
            (e.status(), e.message()),
            (400, "captcha verification required")
        );
    }
}
