//! The OAuth server MCP clients sign in with: registration (RFC 7591) and the user's consent, which
//! gives a client a code (RFC 6749 with PKCE). `token` is where codes become tokens.

use std::sync::Arc;

use axum::{
    Json, Router,
    extract::State,
    http::{HeaderValue, Method, StatusCode, header},
    middleware::map_response,
    response::Response,
    routing::{get, post},
};
use chrono::{TimeDelta, Utc};
use rusqlite::{OptionalExtension, params};
use serde::Deserialize;
use serde_json::{Value, json};
use url::{Host, Url, form_urlencoded};
use uuid::Uuid;

use crate::{
    Connection,
    app::App,
    controllers::device,
    error::{Error, Result, err},
    middleware::cors::cross_origin,
    middleware::{
        auth::{self, Identity},
        endpoint::{Role, allow, public},
        extract::{BaseUrl, Query, Raw, json as parse},
    },
    models::credential::Scope,
    services::mcp,
    time::{now, stamp},
};

mod token;

pub use token::{Grant, Rotations, TokenSet, parameters};

const CODE_MINUTES: i64 = 5;
const MAX_URL: usize = 2048;

pub fn routes() -> Router<Arc<App>> {
    // Clients that run in a browser call these from their own origin.
    let clients = Router::new()
        .route(
            "/api/oauth/register",
            post(public(register).per_ip(10).body_limit(64 << 10)),
        )
        .merge(device::client_routes())
        .merge(token::routes())
        .layer(map_response(no_store))
        .merge(token::logout_routes());
    Router::new()
        .route("/api/oauth/client", get(allow(Role::User, client)))
        .route("/api/oauth/approve", post(allow(Role::User, approve)))
        .route("/api/oauth/deny", post(allow(Role::User, deny)))
        .merge(cross_origin(clients, mcp::cors([Method::POST])))
}

/// What holds a credential is not for a cache to keep (RFC 6749, 5.1).
async fn no_store(mut response: Response) -> Response {
    let headers = response.headers_mut();
    headers.insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
    headers.insert(header::PRAGMA, HeaderValue::from_static("no-cache"));
    response
}

#[derive(Default, Deserialize)]
#[serde(default)]
struct Registration {
    client_name: String,
    redirect_uris: Vec<String>,
}

fn register(State(app): State<Arc<App>>, Raw(body): Raw) -> Result<(StatusCode, Json<Value>)> {
    let bad = |description: &str| {
        Error::json(
            StatusCode::BAD_REQUEST,
            json!({"error": "invalid_client_metadata", "error_description": description}),
        )
    };
    let Registration {
        client_name,
        redirect_uris,
    } = parse(&body)
        .map_err(|_| bad("body must be a JSON object with client_name and redirect_uris"))?;
    let name = client_name.trim();
    if !(1..=100).contains(&name.chars().count()) {
        return Err(bad(
            "client_name is required and must be at most 100 characters",
        ));
    }
    if !(1..=10).contains(&redirect_uris.len()) {
        return Err(bad("redirect_uris must contain between 1 and 10 entries"));
    }
    for uri in &redirect_uris {
        redirect_url(uri).map_err(|reason| bad(&reason))?;
    }
    let id = Uuid::new_v4().to_string();
    let at = Utc::now();
    app.db()?.execute(
        "INSERT INTO oauth_clients(id,name,redirect_uris,created_at) VALUES(?,?,?,?)",
        params![id, name, json!(redirect_uris), stamp(at)],
    )?;
    let registered = json!({
        "client_id": id,
        "client_name": name,
        "redirect_uris": redirect_uris,
        "grant_types": ["authorization_code", "refresh_token"],
        "response_types": ["code"],
        "token_endpoint_auth_method": "none",
        "client_id_issued_at": at.timestamp(),
    });
    Ok((StatusCode::CREATED, Json(registered)))
}

/// An address a client may have its users sent back to, or why it may not.
fn redirect_url(raw: &str) -> std::result::Result<Url, String> {
    if raw.is_empty() || raw.len() > MAX_URL {
        return Err(format!(
            "redirect_uri must be a non-empty URL of at most {MAX_URL} characters"
        ));
    }
    let refused = |reason: &str| format!("redirect_uri {raw:?}{reason}");
    // The parser would drop these, and what is stored is not what it parsed.
    if raw.contains(char::is_control) || raw.trim() != raw {
        return Err(refused(" is not a valid URL"));
    }
    let url = Url::parse(raw).map_err(|error| match error {
        url::ParseError::RelativeUrlWithoutBase => refused(" must be absolute"),
        url::ParseError::EmptyHost => refused(" must have a host"),
        _ => refused(" is not a valid URL"),
    })?;
    if url.fragment().is_some() {
        return Err(refused(" must not contain a fragment"));
    }
    if !url.username().is_empty() || url.password().is_some() {
        return Err(refused(" must not contain a user name"));
    }
    match url.scheme() {
        "http" | "https" if !names_host(raw) => Err(refused(" must have a host")),
        "http" if !is_loopback(&url) => {
            Err(refused(": http is only allowed for loopback addresses"))
        }
        scheme @ ("javascript" | "data" | "vbscript" | "file" | "blob" | "about") => {
            Err(refused(&format!(": scheme {scheme:?} is not allowed")))
        }
        _ => Ok(url),
    }
}

/// Whether the host is where it belongs. The parser finds one in `https:host` and `https:///host` too,
/// which not every client reads alike.
fn names_host(raw: &str) -> bool {
    raw.split_once("://")
        .is_some_and(|(_, rest)| !rest.starts_with(['/', '\\']))
}

fn is_loopback(url: &Url) -> bool {
    match url.host() {
        Some(Host::Domain(name)) => name == "localhost",
        Some(Host::Ipv4(ip)) => ip == std::net::Ipv4Addr::LOCALHOST,
        Some(Host::Ipv6(ip)) => ip.is_loopback(),
        None => false,
    }
}

/// Whether `presented` is one of the addresses a client registered. A program on the user's machine
/// listens on whatever port is free (RFC 8252, 7.3), so that one is not compared.
fn is_registered(registered: &[String], raw: &str, presented: &Url) -> bool {
    registered.iter().any(|known| {
        known == raw
            || presented.scheme() == "http"
                && redirect_url(known).is_ok_and(|known| {
                    known.scheme() == "http"
                        && known.host() == presented.host()
                        && known.path() == presented.path()
                })
    })
}

struct Client {
    name: String,
    redirect_uris: Vec<String>,
}

impl Client {
    fn find(db: &Connection, id: &str) -> Result<Option<Self>> {
        let found: Option<(String, Value)> = db
            .query_row(
                "SELECT name,redirect_uris FROM oauth_clients WHERE id=?",
                [id],
                |row| Ok((row.get(0)?, row.get(1)?)),
            )
            .optional()?;
        Ok(found.map(|(name, uris)| Self {
            name,
            redirect_uris: serde_json::from_value(uris).unwrap_or_default(),
        }))
    }
}

/// What the consent page shows before the user decides.
fn client(State(app): State<Arc<App>>, user: Identity, query: Query) -> Result<Json<Value>> {
    let id = query.text("client_id");
    if id.is_empty() {
        return Err(err(400, "client_id is required"));
    }
    let db = app.read()?;
    let client = Client::find(&db, id)?.ok_or_else(|| err(404, "not_found"))?;
    Ok(Json(json!({
        "clientName": client.name,
        "grantee": device::Grantee::read(&db, user.id)?,
    })))
}

/// The authorization request the consent page answers.
#[derive(Default, Deserialize)]
#[serde(default)]
struct Authorization {
    client_id: String,
    redirect_uri: String,
    state: String,
    code_challenge: String,
    code_challenge_method: String,
    resource: String,
    scope: String,
}

impl Authorization {
    fn read(body: &[u8]) -> Result<Self> {
        parse(body).map_err(|_| err(400, "invalid_request"))
    }

    /// Nothing may be sent to an address before it is known to be the client's.
    fn check_target(&self, db: &Connection) -> Result<()> {
        let client =
            Client::find(db, &self.client_id)?.ok_or_else(|| err(400, "invalid_client"))?;
        redirect_url(&self.redirect_uri)
            .ok()
            .filter(|url| is_registered(&client.redirect_uris, &self.redirect_uri, url))
            .map(|_| ())
            .ok_or_else(|| err(400, "invalid_redirect_uri"))
    }

    /// Where the browser takes the answer.
    fn answer(&self, key: &str, value: &str) -> Json<Value> {
        let mut query = form_urlencoded::Serializer::new(String::new());
        query.append_pair(key, value);
        if !self.state.is_empty() {
            query.append_pair("state", &self.state);
        }
        let uri = &self.redirect_uri;
        let separator = if uri.contains('?') { '&' } else { '?' };
        Json(json!({"redirectTo": format!("{uri}{separator}{}", query.finish())}))
    }

    fn scope(&self) -> Scope {
        let write = Scope::Write.as_str();
        if self.scope.split_whitespace().any(|scope| scope == write) {
            Scope::Write
        } else {
            Scope::Read
        }
    }
}

fn approve(
    State(app): State<Arc<App>>,
    user: Identity,
    BaseUrl(base): BaseUrl,
    Raw(body): Raw,
) -> Result<Json<Value>> {
    let request = Authorization::read(&body)?;
    let mut db = app.db()?;
    let tx = db.transaction()?;
    request.check_target(&tx)?;
    if request.code_challenge_method != "S256"
        || !is_pkce(&request.code_challenge)
        || request.state.len() > MAX_URL
    {
        return Err(err(400, "invalid_request"));
    }
    check_resource(&base, &request.resource)?;
    let code = auth::opaque("twa_");
    tx.execute(
        "DELETE FROM authorization_codes WHERE expires_at<?",
        [now()],
    )?;
    tx.execute(
        "INSERT INTO authorization_codes(code_hash,client_id,user_id,redirect_uri,code_challenge,
            scope,expires_at,created_at)
         VALUES(?,?,?,?,?,?,?,?)",
        params![
            auth::hash(&code),
            request.client_id,
            user.id,
            request.redirect_uri,
            request.code_challenge,
            request.scope(),
            stamp(Utc::now() + TimeDelta::minutes(CODE_MINUTES)),
            now()
        ],
    )?;
    tx.commit()?;
    Ok(request.answer("code", &code))
}

fn deny(State(app): State<Arc<App>>, _: Identity, Raw(body): Raw) -> Result<Json<Value>> {
    let request = Authorization::read(&body)?;
    request.check_target(&*app.read()?)?;
    Ok(request.answer("error", "access_denied"))
}

/// Whether `text` can be a PKCE verifier or challenge (RFC 7636, 4.1).
fn is_pkce(text: &str) -> bool {
    (43..=128).contains(&text.len())
        && text
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"._~-".contains(&b))
}

/// Refuses a token for another server than this one (RFC 8707).
fn check_resource(base: &str, resource: &str) -> Result<()> {
    let same_origin = || {
        let (resource, issuer) = (Url::parse(resource).ok()?, Url::parse(base).ok()?);
        Some(resource.origin() == issuer.origin())
    };
    if resource.is_empty() || resource.len() <= MAX_URL && same_origin() == Some(true) {
        Ok(())
    } else {
        Err(err(400, "invalid_target"))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_redirect_goes_to_a_program_or_over_https() {
        for uri in [
            "https://app.example.com/callback?a=b",
            "http://localhost:4321/callback",
            "http://127.0.0.1/",
            "http://[::1]:9/x",
            "cursor://anysphere.cursor-mcp/oauth/callback",
            "com.example.app:/done",
        ] {
            assert!(redirect_url(uri).is_ok(), "{uri}");
        }
        for uri in [
            "",
            "/callback",
            "callback",
            "https://",
            "https:app.example.com/callback",
            "https:///app.example.com/callback",
            "https://app.example.com/#done",
            "https://user@app.example.com/",
            "http://example.com/callback",
            "http://localhost.example.com/",
            "http://localhost@example.com/",
            "javascript:alert(1)",
            "JavaScript:alert(1)",
            "data:text/html,x",
            " https://app.example.com/",
            "https://app.exa\tmple.com/",
        ] {
            assert!(redirect_url(uri).is_err(), "{uri}");
        }
        assert!(redirect_url(&format!("https://x.com/{}", "a".repeat(MAX_URL))).is_err());
    }

    #[test]
    fn only_the_port_of_a_loopback_address_may_differ() {
        let known = [
            "http://localhost/callback".to_owned(),
            "https://app.example.com/callback".to_owned(),
        ];
        let matches = |uri| is_registered(&known, uri, &redirect_url(uri).unwrap());
        assert!(matches("http://localhost:4321/callback"));
        assert!(matches("https://app.example.com/callback"));
        assert!(!matches("http://127.0.0.1:4321/callback"));
        assert!(!matches("http://localhost:4321/other"));
        assert!(!matches("https://app.example.com:444/callback"));
    }

    #[test]
    fn a_token_is_for_this_server() {
        let base = "https://t.example.com";
        assert!(check_resource(base, "").is_ok());
        assert!(check_resource(base, "https://t.example.com/mcp").is_ok());
        assert!(check_resource(base, "https://other.example.com/mcp").is_err());
        assert!(check_resource(base, "mcp").is_err());
    }
}
