use super::*;
use plan::field;
use reqwest::blocking::Client;

fn setting(k: &str) -> String {
    env::var(k).unwrap_or_default()
}
pub fn password_enabled() -> bool {
    setting("DISABLE_PASSWORD_LOGIN") != "true"
}
fn client() -> anyhow::Result<Client> {
    Ok(egress::builder().timeout(Duration::from_secs(10)).build()?)
}
pub struct Provider {
    name: &'static str,
    id: String,
    secret: String,
    auth: String,
    token: String,
    info: String,
    issuer: String,
    keys: String,
    scope: String,
}
fn email_verified(provider: &str, info: &Value) -> bool {
    let claim = |key: &str| match &info[key] {
        Value::Bool(b) => *b,
        Value::String(s) => s.eq_ignore_ascii_case("true"),
        _ => false,
    };
    match provider {
        "github" => true,
        "google" => claim("verified_email") || claim("email_verified"),
        "oidc" => claim("email_verified"),
        _ => false,
    }
}

pub fn providers() -> Vec<Provider> {
    let mut list = vec![];
    for (name, auth, token, info, scope) in [
        (
            "google",
            "https://accounts.google.com/o/oauth2/auth",
            "https://oauth2.googleapis.com/token",
            "https://www.googleapis.com/oauth2/v2/userinfo",
            "email profile",
        ),
        (
            "github",
            "https://github.com/login/oauth/authorize",
            "https://github.com/login/oauth/access_token",
            "https://api.github.com/user",
            "user:email",
        ),
        ("oidc", "", "", "", "openid email profile"),
    ] {
        let prefix = name.to_uppercase();
        let id = setting(&format!("{prefix}_CLIENT_ID"));
        let secret = setting(&format!("{prefix}_CLIENT_SECRET"));
        if id.is_empty() || secret.is_empty() {
            continue;
        }
        let mut provider = Provider {
            name,
            id,
            secret,
            auth: auth.into(),
            token: token.into(),
            info: info.into(),
            issuer: String::new(),
            keys: String::new(),
            scope: scope.into(),
        };
        if name == "oidc" {
            let url = setting("OIDC_DISCOVERY_URL");
            if url.is_empty() {
                provider.auth = setting("OIDC_AUTH_URL");
                provider.token = setting("OIDC_TOKEN_URL");
                provider.info = setting("OIDC_USER_INFO_URL");
                if let Ok(url) = url::Url::parse(&provider.auth) {
                    provider.issuer = url.origin().ascii_serialization()
                }
            } else {
                let discover = || -> anyhow::Result<Value> {
                    Ok(client()?.get(url).send()?.error_for_status()?.json()?)
                };
                let Ok(doc) = discover() else {
                    monitoring::capture(
                        "OIDC provider init failed (discovery URL may be unreachable)",
                    );
                    continue;
                };
                provider.auth = field(&doc, "authorization_endpoint").into();
                provider.token = field(&doc, "token_endpoint").into();
                provider.info = field(&doc, "userinfo_endpoint").into();
                provider.keys = field(&doc, "jwks_uri").into();
                provider.issuer = field(&doc, "issuer").into();
            }
            if provider.auth.is_empty() || provider.token.is_empty() || provider.issuer.is_empty() {
                continue;
            }
            for scope in setting("OIDC_EXTRA_SCOPES")
                .split(',')
                .map(str::trim)
                .filter(|s| !s.is_empty())
            {
                provider.scope.push(' ');
                provider.scope.push_str(scope)
            }
        }
        list.push(provider)
    }
    list
}
pub fn list(app: &App) -> Value {
    let mut labels = json!({});
    let name = setting("OIDC_DISPLAY_NAME");
    if !name.is_empty() {
        labels["oidc"] = json!(name)
    }
    json!({"providers":app.providers.iter().map(|p|p.name).collect::<Vec<_>>(),"providerLabels":labels,"passwordLoginEnabled":password_enabled()})
}

impl Provider {
    fn callback(&self, c: &Call) -> String {
        format!("{}/api/auth/callback/{}", c.base, self.name)
    }
    fn claims(&self, http: &Client, token: &str) -> anyhow::Result<Value> {
        use jsonwebtoken::{
            Algorithm, DecodingKey, Validation, decode, decode_header, jwk::JwkSet,
        };
        let header = decode_header(token)?;
        let mut valid = Validation::new(header.alg);
        let key = match header.alg {
            Algorithm::HS256 | Algorithm::HS384 | Algorithm::HS512 => {
                DecodingKey::from_secret(self.secret.as_bytes())
            }
            // Endpoints configured by hand name no key set. The token came straight from the token
            // endpoint, and Go checks its issuer, audience and expiry only.
            _ if self.keys.is_empty() => {
                valid.insecure_disable_signature_validation();
                DecodingKey::from_secret(&[])
            }
            _ => {
                let keys: JwkSet = http.get(&self.keys).send()?.error_for_status()?.json()?;
                let key = header
                    .kid
                    .as_deref()
                    .and_then(|k| keys.find(k))
                    .ok_or_else(|| anyhow::anyhow!("unknown signing key"))?;
                DecodingKey::from_jwk(key)?
            }
        };
        valid.set_issuer(&[&self.issuer]);
        valid.set_audience(&[&self.id]);
        valid.set_required_spec_claims(&["iss", "aud", "exp", "sub"]);
        Ok(decode::<Value>(token, &key, &valid)?.claims)
    }
    fn exchange(&self, c: &Call, code: &str) -> anyhow::Result<Value> {
        let http = client()?;
        let redirect = self.callback(c);
        let mut params = vec![
            ("grant_type", "authorization_code"),
            ("code", code),
            ("redirect_uri", &redirect),
        ];
        let request = || http.post(&self.token).header("Accept", "application/json");
        let mut response = request()
            .basic_auth(&self.id, Some(&self.secret))
            .form(&params)
            .send()?;
        if matches!(response.status().as_u16(), 400 | 401) {
            params.extend([
                ("client_id", self.id.as_str()),
                ("client_secret", self.secret.as_str()),
            ]);
            response = request().form(&params).send()?;
        }
        let tokens: Value = response.error_for_status()?.json()?;
        let token = field(&tokens, "access_token");
        anyhow::ensure!(!token.is_empty(), "missing access token");
        let get = |url: &str| -> anyhow::Result<Value> {
            Ok(http
                .get(url)
                .bearer_auth(token)
                .send()?
                .error_for_status()?
                .json()?)
        };
        let mut user = if self.name == "oidc" {
            self.claims(&http, field(&tokens, "id_token"))?
        } else {
            json!({})
        };
        if !self.info.is_empty() {
            let info = get(&self.info)?;
            if self.name == "oidc" {
                anyhow::ensure!(info["sub"] == user["sub"], "identity mismatch")
            }
            for (key, value) in info.as_object().into_iter().flatten() {
                user[key] = value.clone()
            }
        }
        if self.name == "github" && field(&user, "email").is_empty() {
            let emails = get("https://api.github.com/user/emails")?;
            if let Some(mail) = emails
                .as_array()
                .into_iter()
                .flatten()
                .find(|m| m["primary"] == true && m["verified"] == true)
            {
                user["email"] = mail["email"].clone()
            }
        }
        Ok(user)
    }
}

fn role(info: &Value) -> Option<&'static str> {
    let path = setting("OIDC_ROLE_CLAIM");
    let map: Value = crate::go_json::from_str(&setting("OIDC_ROLE_MAP")).ok()?;
    let claim = path.split('.').fold(info, |v, k| &v[k]);
    let groups = claim
        .as_array()
        .map(|a| a.as_slice())
        .unwrap_or_else(|| std::slice::from_ref(claim));
    ["admin", "user", "readonly"].into_iter().find(|role| {
        groups
            .iter()
            .filter_map(Value::as_str)
            .any(|g| map[g] == *role)
    })
}
fn redirect(target: String) -> Response {
    frontend::redirect("GET", StatusCode::SEE_OTHER, &target)
}
/// Go's url.QueryEscape.
fn query_escape(s: &str) -> String {
    s.bytes()
        .map(|b| match b {
            b' ' => "+".to_owned(),
            b if b.is_ascii_alphanumeric() || b"-_.~".contains(&b) => (b as char).to_string(),
            b => format!("%{b:02X}"),
        })
        .collect()
}
fn failed(c: &Call, reason: &str) -> Response {
    redirect(format!("{}/login?error={reason}", c.base))
}
fn binding(provider: &str, state: &str, cookie: &str) -> String {
    auth::hash(&format!("{provider}\n{state}\n{cookie}"))
}
pub fn browser(app: &App, c: &Call) -> Result<Response> {
    let start = c.path.starts_with("auth/start/");
    let name = c.path.rsplit('/').next().unwrap();
    let fail = || Ok(failed(c, "oauth_failed"));
    let Some(provider) = app.providers.iter().find(|p| p.name == name) else {
        return if start {
            Err(err(400, "Unknown OAuth provider"))
        } else {
            fail()
        };
    };
    if start {
        let state = base64::Engine::encode(
            &base64::engine::general_purpose::URL_SAFE,
            (0..4)
                .flat_map(|_| *Uuid::new_v4().as_bytes())
                .collect::<Vec<_>>(),
        );
        let cookie = auth::opaque("");
        let callback = provider.callback(c);
        let mut params = [
            ("client_id", provider.id.as_str()),
            ("redirect_uri", &callback),
            ("response_type", "code"),
            ("scope", &provider.scope),
            ("state", &state),
        ];
        params.sort();
        let url = format!(
            "{}{}{}",
            provider.auth,
            if provider.auth.contains('?') {
                '&'
            } else {
                '?'
            },
            params
                .iter()
                .map(|(k, v)| format!("{k}={}", query_escape(v)))
                .collect::<Vec<_>>()
                .join("&")
        );
        let db = app.db()?;
        db.execute("DELETE FROM oauth_sessions WHERE expires_at<=?", [now()])?;
        db.execute(
            "INSERT INTO oauth_sessions(id,data,expires_at) VALUES(?,?,?)",
            params![
                binding(name, &state, &cookie),
                name.as_bytes(),
                stamp(Utc::now() + chrono::Duration::minutes(10))
            ],
        )?;
        let secure = if c.base.starts_with("https://") {
            "; Secure"
        } else {
            ""
        };
        let mut response = frontend::redirect(&c.method, StatusCode::TEMPORARY_REDIRECT, &url);
        response.headers_mut().insert(
            "set-cookie",
            format!("tw_sso={cookie}; Path=/; Max-Age=600; HttpOnly; SameSite=Lax{secure}")
                .parse()
                .map_err(internal)?,
        );
        return Ok(response);
    }
    let code = get(&c.query, "code");
    let state = get(&c.query, "state");
    if code.is_empty()
        || state.is_empty()
        || c.sso_cookie.is_empty()
        || app.db()?.execute(
            "DELETE FROM oauth_sessions WHERE id=? AND expires_at>?",
            params![binding(name, state, &c.sso_cookie), now()],
        )? != 1
    {
        return fail();
    }
    let Ok(info) = provider.exchange(c, code) else {
        return fail();
    };
    let email = field(&info, "email");
    if email.is_empty() {
        return Ok(failed(c, "oauth_no_email"));
    }
    let sub = match &info[if name == "oidc" { "sub" } else { "id" }] {
        Value::String(s) if !s.is_empty() => s.clone(),
        Value::Number(n) => n.to_string(),
        _ => return fail(),
    };
    let avatar = field(
        &info,
        if name == "github" {
            "avatar_url"
        } else {
            "picture"
        },
    );
    let verified = email_verified(name, &info);
    let auto = name == "oidc" && setting("OIDC_AUTO_CREATE_USERS") == "true";
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let existing = tx
        .query_row(
            "SELECT id FROM users WHERE oauth_provider=? AND oauth_user_id=?",
            params![name, sub],
            |r| r.get::<_, i64>(0),
        )
        .optional()?;
    let user = if let Some(id) = existing {
        id
    } else if let Some(id) = tx
        .query_row(
            "SELECT id FROM users WHERE lower(email)=lower(?)",
            [email],
            |r| r.get::<_, i64>(0),
        )
        .optional()?
    {
        tx.execute(
            "UPDATE users SET oauth_provider=?,oauth_user_id=?,avatar_url=? WHERE id=?",
            params![name, sub, avatar, id],
        )?;
        id
    } else {
        if !auto&&!cloud_mode()&&tx.prepare("SELECT 1 FROM organizations")?.exists([])?&&(!verified||!tx.prepare("SELECT 1 FROM invitations WHERE lower(email)=lower(?) AND status='pending' AND expires_at>?")?.exists(params![email,now()])?){return Ok(failed(c,"invite_required"))}
        let display = ["name", "nickname", "login"]
            .into_iter()
            .map(|k| field(&info, k))
            .find(|x| !x.is_empty())
            .unwrap_or(email);
        tx.execute("INSERT INTO users(email,name,password,oauth_provider,oauth_user_id,avatar_url,created_at) VALUES(?,?,'',?,?,?,?)",params![email,display,name,sub,avatar,now()])?;
        tx.last_insert_rowid()
    };
    if verified {
        tx.execute("UPDATE users SET email_verified_at=? WHERE id=? AND password='' AND lower(email)=lower(?) AND email_verified_at IS NULL",params![now(),user,email])?;
    }
    let mut needs = !tx
        .prepare("SELECT 1 FROM organization_users WHERE user_id=?")?
        .exists([user])?;
    let mapped = if name == "oidc" { role(&info) } else { None };
    if auto && needs && !cloud_mode() {
        let org = field(&info, &setting("OIDC_ORG_CLAIM"));
        if let Some(id)=tx.query_row("SELECT id FROM organizations ORDER BY CASE WHEN name=? THEN 0 ELSE 1 END,id LIMIT 1",[org],|r|r.get::<_,i64>(0)).optional()?{
            tx.execute("INSERT INTO organization_users(user_id,organization_id,role,created_at) VALUES(?,?,?,?)",params![user,id,mapped.unwrap_or("user"),now()])?;
            needs=false;
        }
    } else if let Some(role) = mapped {
        tx.execute(
            "UPDATE organization_users SET role=? WHERE user_id=? AND role!='owner'",
            params![role, user],
        )?;
    }
    let email: String = tx.query_row("SELECT email FROM users WHERE id=?", [user], |r| r.get(0))?;
    let token = auth::issue(app, &tx, user, &email, "", "", "")?;
    tx.commit()?;
    Ok(redirect(format!(
        "{}/auth/callback#token={}&needsSetup={needs}",
        c.base,
        field(&token, "access_token")
    )))
}

pub fn create(app: &App, c: &Call, user: i64) -> Result {
    let setup = c.path == "auth/finish-setup";
    let v: Value = parse(&c.body).map_err(|error| {
        if setup {
            error
        } else {
            err(400, "Organization name is required")
        }
    })?;
    let name = field(&v, if setup { "organizationName" } else { "name" });
    let timezone = field(&v, "timezone").trim();
    if setup && (name.is_empty() || timezone.is_empty()) {
        return Err(invalid());
    }
    if name.is_empty() {
        return Err(err(400, "Organization name is required"));
    }
    let name = name.trim();
    if !setup && !(1..=100).contains(&name.chars().count()) {
        return Err(validation(
            "Organization name must be between 1 and 100 characters",
        ));
    }
    let timezone = if timezone.is_empty() { "UTC" } else { timezone };
    if !setup && timezone.parse::<chrono_tz::Tz>().is_err() {
        return Err(validation("Invalid timezone"));
    }
    let project = field(&v, "projectName");
    let framework = field(&v, "framework");
    if setup && project.is_empty() != framework.is_empty() {
        return Err(err(
            400,
            "projectName and framework must be provided together",
        ));
    }
    let mut db = app.signup()?;
    let tx = db.transaction()?;
    if !setup {
        ext::limit_organization(&tx, user)?;
    }
    if setup
        && !tx
            .prepare("SELECT 1 FROM users WHERE id=?")?
            .exists([user])?
    {
        return Err(err(401, ""));
    }
    if setup
        && tx
            .prepare("SELECT 1 FROM organization_users WHERE user_id=?")?
            .exists([user])?
    {
        return Err(err(409, "Setup already complete"));
    }
    if !cloud_mode() && tx.prepare("SELECT 1 FROM organizations")?.exists([])? {
        return Err(if setup {
            err(
                409,
                "An organization already exists. Please ask an admin to invite you.",
            )
        } else {
            validation(
                "This instance already has an organization. Ask an administrator to invite you to it.",
            )
        });
    }
    let created_at = Utc::now();
    let created_at_str = stamp(created_at);
    tx.execute(
        "INSERT INTO organizations(name,timezone,created_at) VALUES(?,?,?)",
        params![name, timezone, created_at_str],
    )?;
    let id = tx.last_insert_rowid();
    tx.execute("INSERT INTO organization_users(user_id,organization_id,role,created_at) VALUES (?,?,'owner',?)",params![user,id,created_at_str])?;
    let (user_email, user_name): (String, String) =
        tx.query_row("SELECT email,name FROM users WHERE id=?", [user], |r| {
            Ok((r.get(0)?, r.get(1)?))
        })?;
    ext::organization_created(
        &tx,
        ext::CreatedOrg {
            id,
            name: name.into(),
            timezone: timezone.into(),
            created_at,
        },
        ext::CreatedUser {
            id: user,
            email: user_email,
            name: user_name,
        },
        &c.cookies,
    )?;
    let mut result = json!({"id":id,"name":name,"role":"owner","timezone":timezone});
    if setup {
        if !project.is_empty() {
            account::insert_project(&tx, id, project, framework, user, 400)?;
        }
        result = account::bundle(&tx, user, &c.base)?;
        let token = auth::issue(app, &tx, user, field(&result["user"], "email"), "", "", "")?;
        result["token"] = token["access_token"].clone();
        result["project"] = result["projects"][0].clone();
        if !project.is_empty() {
            result["project"]["healthcheckPaths"] = Value::Null;
            result["project"]["role"] = json!("");
        }
        crate::go_json::order(&mut result, &["token", "user", "project"]);
    }
    tx.commit()?;
    Ok(result)
}

#[cfg(test)]
mod verified_tests {
    use super::*;

    #[test]
    fn providers_vouch_for_emails_like_go() {
        assert!(email_verified("github", &json!({})));
        assert!(email_verified("google", &json!({"verified_email": true})));
        assert!(email_verified("google", &json!({"email_verified": "TRUE"})));
        assert!(email_verified("google", &json!({"email_verified": true})));
        assert!(!email_verified("google", &json!({"email_verified": "yes"})));
        assert!(email_verified("oidc", &json!({"email_verified": "True"})));
        assert!(!email_verified("oidc", &json!({"verified_email": true})));
        assert!(!email_verified("oidc", &json!({})));
    }
}
