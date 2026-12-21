use super::*;
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use subtle::ConstantTimeEq;
use traceway_rust::gourl::{go_url, port};
use url::Url;

fn redirect(raw: &str) -> Option<Url> {
    if raw.len() > 2048 || raw.chars().any(|c| c.is_control()) || raw.trim() != raw {
        return None;
    }
    let u = Url::parse(raw).ok()?;
    if u.fragment().is_some() || !u.username().is_empty() || u.password().is_some() {
        return None;
    }
    match u.scheme() {
        "javascript" | "data" | "vbscript" | "file" | "blob" | "about" => None,
        "http" if !matches!(u.host_str(), Some("localhost" | "127.0.0.1" | "[::1]")) => None,
        _ => Some(u),
    }
}
fn pkce(value: &str) -> bool {
    (43..=128).contains(&value.len())
        && value
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || b"._~-".contains(&c))
}
fn target(c: &Call, resource: &str) -> Result<()> {
    if resource.is_empty() {
        return Ok(());
    }
    let bad = || err(400, "invalid_target");
    let issuer = Url::parse(&c.base).map_err(|_| bad())?;
    if resource.len() > 2048 || Url::parse(resource).map_err(|_| bad())?.origin() != issuer.origin()
    {
        return Err(bad());
    }
    Ok(())
}
fn redirect_error(raw: &str) -> Option<String> {
    let q = sdk::doc::go_quote(raw);
    if raw.is_empty() || raw.len() > 2048 {
        return Some("redirect_uri must be a non-empty URL of at most 2048 characters".into());
    }
    let Some((scheme, authority, fragment)) = go_url(raw) else {
        return Some(format!("redirect_uri {q} is not a valid URL"));
    };
    if scheme.is_empty() {
        return Some(format!("redirect_uri {q} must be absolute"));
    }
    if !fragment.is_empty() {
        return Some(format!("redirect_uri {q} must not contain a fragment"));
    }
    let hostname = match authority.rfind(':') {
        Some(i) if port(&authority[i..]) => &authority[..i],
        _ => authority.as_str(),
    };
    let hostname = hostname
        .strip_prefix('[')
        .and_then(|h| h.strip_suffix(']'))
        .unwrap_or(hostname);
    match scheme.as_str() {
        "https" if authority.is_empty() => Some(format!("redirect_uri {q} must have a host")),
        "http" if !matches!(hostname, "localhost" | "127.0.0.1" | "::1") => Some(format!(
            "redirect_uri {q}: http is only allowed for loopback addresses"
        )),
        "javascript" | "data" | "vbscript" | "file" | "blob" | "about" => Some(format!(
            "redirect_uri {q}: scheme {} is not allowed",
            sdk::doc::go_quote(&scheme)
        )),
        _ => None,
    }
}
pub fn register(app: &App, c: &Call) -> Result<Response> {
    c.no_store(true);
    let bad = |description: &str| {
        let body = json!({"error":"invalid_client_metadata","error_description":description});
        Ok((StatusCode::BAD_REQUEST, Json(body)).into_response())
    };
    let body = gobind::readable(&c.body).unwrap_or_else(|| c.body.to_vec());
    let Ok(input) = gobind::bind(
        &body,
        "RegisterClientRequest",
        &[
            ("client_name", gobind::Go::Text),
            ("redirect_uris", gobind::Go::Texts),
        ],
    ) else {
        return bad("body must be a JSON object with client_name and redirect_uris");
    };
    let name = input["client_name"].as_str().unwrap_or_default().trim();
    let uris: Vec<String> = input["redirect_uris"]
        .as_array()
        .map(Vec::as_slice)
        .unwrap_or_default()
        .iter()
        .map(|u| u.as_str().unwrap_or_default().to_owned())
        .collect();
    if name.is_empty() || name.chars().count() > 100 {
        return bad("client_name is required and must be at most 100 characters");
    }
    if uris.is_empty() || uris.len() > 10 {
        return bad("redirect_uris must contain between 1 and 10 entries");
    }
    if let Some(e) = uris.iter().find_map(|u| redirect_error(u)) {
        return bad(e.as_str());
    }
    let id = Uuid::new_v4().to_string();
    let at = Utc::now();
    app.db()?.execute(
        "INSERT INTO oauth_clients(id,name,redirect_uris,created_at) VALUES(?,?,?,?)",
        params![id, name, json!(uris), stamp(at)],
    )?;
    let body = json!({"client_id":id,"client_name":name,"redirect_uris":uris,"grant_types":["authorization_code","refresh_token"],"response_types":["code"],"token_endpoint_auth_method":"none","client_id_issued_at":at.timestamp()});
    Ok((StatusCode::CREATED, Json(body)).into_response())
}

pub fn consent(app: &App, c: &Call, user: i64) -> Result {
    let req = if c.method == "GET" {
        c.query.clone()
    } else {
        use gobind::Go::Text;
        const FIELDS: gobind::Fields = &[
            ("client_id", Text),
            ("redirect_uri", Text),
            ("state", Text),
            ("code_challenge", Text),
            ("code_challenge_method", Text),
            ("resource", Text),
            ("scope", Text),
        ];
        let fields = if c.path == "oauth/approve" {
            FIELDS
        } else {
            &FIELDS[..3]
        };
        let input = gobind::bind(&c.body, "", fields).map_err(|_| err(400, "invalid_request"))?;
        input
            .as_object()
            .into_iter()
            .flatten()
            .filter_map(|(k, v)| Some((k.clone(), v.as_str()?.to_owned())))
            .collect()
    };
    let client = get(&req, "client_id");
    let mut db = app.db()?;
    let tx = db.transaction()?;
    if c.method == "GET" && client.is_empty() {
        return Err(err(400, "client_id is required"));
    }
    let (name, uris) = tx
        .query_row(
            "SELECT name,redirect_uris FROM oauth_clients WHERE id=?",
            [client],
            |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, crate::go_json::Column>(1).map(|c| c.0)?,
                ))
            },
        )
        .optional()?
        .ok_or_else(|| {
            if c.method == "GET" {
                err(404, "not_found")
            } else {
                err(400, "invalid_client")
            }
        })?;
    if c.method == "GET" {
        return Ok(json!({"clientName":name,"grantee":device::grantee(&tx,user)?}));
    }
    let raw = get(&req, "redirect_uri");
    let invalid_uri = || err(400, "invalid_redirect_uri");
    let u = redirect(raw).ok_or_else(invalid_uri)?;
    if !uris
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(Value::as_str)
        .any(|s| {
            s == raw
                || u.scheme() == "http"
                    && redirect(s).is_some_and(|r| {
                        r.scheme() == "http" && r.host() == u.host() && r.path() == u.path()
                    })
        })
    {
        return Err(invalid_uri());
    }
    let state = get(&req, "state");
    let mut pairs = url::form_urlencoded::Serializer::new(String::new());
    if c.path == "oauth/approve" {
        let challenge = get(&req, "code_challenge");
        if get(&req, "code_challenge_method") != "S256" || !pkce(challenge) || state.len() > 2048 {
            return Err(err(400, "invalid_request"));
        }
        target(c, get(&req, "resource"))?;
        let scope = if get(&req, "scope")
            .split_whitespace()
            .any(|s| s == "traceway:write")
        {
            "traceway:write"
        } else {
            "traceway:read"
        };
        let code = auth::opaque("twa_");
        tx.execute(
            "DELETE FROM authorization_codes WHERE expires_at<?",
            [now()],
        )?;
        tx.execute("INSERT INTO authorization_codes(code_hash,client_id,user_id,redirect_uri,code_challenge,scope,expires_at,created_at) VALUES(?,?,?,?,?,?,?,?)",params![auth::hash(&code),client,user,raw,challenge,scope,stamp(Utc::now()+chrono::Duration::minutes(5)),now()])?;
        pairs.append_pair("code", &code);
    } else {
        pairs.append_pair("error", "access_denied");
    }
    if !state.is_empty() {
        pairs.append_pair("state", state);
    }
    tx.commit()?;
    let sep = if raw.contains('?') { '&' } else { '?' };
    Ok(json!({"redirectTo":format!("{raw}{sep}{}",pairs.finish())}))
}

pub fn redeem(app: &App, c: &Call, req: &Query) -> Result {
    target(c, get(req, "resource"))?;
    let bad = || err(400, "invalid_grant");
    if ["code", "client_id", "code_verifier", "redirect_uri"]
        .iter()
        .any(|k| get(req, k).is_empty())
    {
        return Err(bad());
    }
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let (user,client,uri,challenge,scope,expires)=tx.query_row("DELETE FROM authorization_codes WHERE code_hash=? RETURNING user_id,client_id,redirect_uri,code_challenge,scope,expires_at",[auth::hash(get(req,"code"))],|r|Ok((r.get::<_,i64>(0)?,r.get::<_,String>(1)?,r.get::<_,String>(2)?,r.get::<_,String>(3)?,r.get::<_,String>(4)?,r.get::<_,String>(5)?))).optional()?.ok_or_else(bad)?;
    let verifier = get(req, "code_verifier");
    let proof = URL_SAFE_NO_PAD.encode(Sha256::digest(verifier));
    let email = tx
        .query_row("SELECT email FROM users WHERE id=?", [user], |r| {
            r.get::<_, String>(0)
        })
        .optional()?;
    if email.is_none()
        || date(&display_date(expires))? <= Utc::now()
        || client != get(req, "client_id")
        || uri != get(req, "redirect_uri")
        || !pkce(verifier)
        || !bool::from(proof.as_bytes().ct_eq(challenge.as_bytes()))
    {
        // A failed proof consumes the single-use grant too.
        tx.commit()?;
        return Err(bad());
    }
    let tokens = auth::issue(
        app,
        &tx,
        user,
        &email.unwrap(),
        &scope,
        &client,
        &Uuid::new_v4().to_string(),
    )?;
    tx.commit()?;
    Ok(tokens)
}
