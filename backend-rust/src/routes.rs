use super::*;
use std::sync::LazyLock;

static ROUTES: LazyLock<HashMap<&'static str, matchit::Router<&'static str>>> =
    LazyLock::new(|| {
        let mut routes = HashMap::<_, matchit::Router<_>>::new();
        for row in include_str!("routes.txt")
            .lines()
            .chain(include_str!("loki.txt").lines())
        {
            let (method, path) = row.split_once(' ').unwrap();
            let pattern = path
                .split('/')
                .map(|s| match s.strip_prefix(':') {
                    Some(key) => format!("{{{key}}}"),
                    None => s.to_owned(),
                })
                .collect::<Vec<_>>()
                .join("/");
            routes
                .entry(method)
                .or_default()
                .insert(pattern, path)
                .unwrap();
        }
        routes
    });
pub fn pattern(method: &str, path: &str) -> Option<&'static str> {
    ROUTES.get(method)?.at(path).ok().map(|m| *m.value)
}
/// Routes whose body Transactional or BufferAuthBody reads before the handler runs.
pub fn buffered(method: &str, route: &str) -> bool {
    include_str!("buffered.txt")
        .lines()
        .any(|l| l.split_once(' ') == Some((method, route)))
}

/// Responses gin's engine writes before any middleware runs.
#[derive(Clone)]
pub struct Bare;

/// The routes outside /api, by method, as cmd/run.go registers them.
pub fn site(method: &str, path: &str) -> bool {
    match path {
        "/health" | "/version" | "/favicon.ico" | "/robots.txt" => method == "GET",
        "/.well-known/oauth-authorization-server"
        | "/.well-known/oauth-protected-resource"
        | "/.well-known/oauth-protected-resource/mcp"
        | "/.well-known/oauth-protected-resource/mcp/write" => matches!(method, "GET" | "OPTIONS"),
        "/mcp" | "/mcp/" | "/mcp/write" | "/mcp/write/" => {
            matches!(method, "GET" | "POST" | "DELETE" | "OPTIONS")
        }
        _ => {
            matches!(method, "GET" | "HEAD")
                && (path.starts_with("/_app/") || path.starts_with("/assets/"))
        }
    }
}

/// gin's RedirectTrailingSlash for a path no route takes but one with or without a final
/// slash does.
pub fn trailing_slash(method: &str, path: &str) -> Option<String> {
    if path == "/" || method == "CONNECT" || site(method, path) {
        return None;
    }
    if path.starts_with("/api/") {
        let api = path.strip_prefix("/api")?;
        return api
            .strip_suffix('/')
            .filter(|p| pattern(method, p).is_some())
            .map(|p| format!("/api{p}"));
    }
    if let Some(p) = path.strip_suffix('/')
        && site(method, p)
    {
        return Some(p.into());
    }
    let longer = format!("{path}/");
    site(method, &longer).then_some(longer)
}

pub fn redirect(req: &Request, path: &str) -> Response {
    let method = req.method().as_str();
    let target = req.extensions().get::<http1::Target>();
    let mut to = target
        .map(|t| t.origin.clone())
        .unwrap_or_default()
        .into_bytes();
    if let Some(prefix) = req
        .headers()
        .get("x-forwarded-prefix")
        .map(|v| frontend::clean_path(&String::from_utf8_lossy(v.as_bytes())))
        .filter(|p| p != ".")
    {
        let mut kept = String::new();
        for c in prefix
            .chars()
            .filter(|c| c.is_ascii_alphanumeric() || matches!(c, '/' | '-'))
        {
            if !(c == '/' && kept.ends_with('/')) {
                kept.push(c)
            }
        }
        to.extend_from_slice(kept.as_bytes());
        to.push(b'/');
    }
    to.extend_from_slice(path.as_bytes());
    match target {
        Some(t) if t.force_query || !t.url.raw_query.is_empty() => {
            to.push(b'?');
            to.extend_from_slice(&t.url.raw_query);
        }
        Some(_) => {}
        None => {
            if let Some(q) = req.uri().query() {
                to.push(b'?');
                to.extend_from_slice(q.as_bytes());
            }
        }
    }
    let status = if method == "GET" {
        StatusCode::MOVED_PERMANENTLY
    } else {
        StatusCode::TEMPORARY_REDIRECT
    };
    let mut response = frontend::redirect_bytes(method, status, &to);
    response.extensions_mut().insert(Bare);
    response
}

pub fn redirect_or_missing(req: &Request) -> Result<Response> {
    match trailing_slash(req.method().as_str(), req.uri().path()) {
        Some(to) => Ok(redirect(req, &to)),
        None => Err(err(404, "Not found")),
    }
}

pub fn cors(path: &str) -> Option<&'static str> {
    match path {
        "/api/report"
        | "/api/recordings"
        | "/api/profiles/ingest"
        | "/api/otel/v1/opamp"
        | "/api/otel/v1/traces"
        | "/api/otel/v1/logs"
        | "/api/otel/v1/metrics"
        | "/api/otel/v1development/profiles"
        | "/api/auth/device/authorize"
        | "/api/auth/device/token"
        | "/api/auth/token"
        | "/api/auth/logout"
        | "/api/oauth/register" => Some("POST, OPTIONS"),
        "/.well-known/oauth-authorization-server"
        | "/.well-known/oauth-protected-resource"
        | "/.well-known/oauth-protected-resource/mcp"
        | "/.well-known/oauth-protected-resource/mcp/write" => Some("GET, OPTIONS"),
        "/mcp" | "/mcp/write" | "/mcp/" | "/mcp/write/" => Some("GET, POST, DELETE, OPTIONS"),
        _ => None,
    }
}

pub fn ip_limit(method: &str, route: &str) -> Option<u32> {
    Some(match (method, route) {
        ("POST", "/forgot-password") => 5,
        (
            "POST",
            "/login"
            | "/register"
            | "/auth/device/authorize"
            | "/oauth/register"
            | "/password-reset/:token"
            | "/invitations/:token/accept"
            | "/ack/:token",
        ) => 10,
        ("GET", "/auth/start/:provider" | "/auth/callback/:provider")
        | ("POST", "/auth/logout")
        | ("PUT", "/setup/plan") => 20,
        (
            "GET",
            "/password-reset/:token" | "/invitations/:token" | "/status/:slug" | "/ack/:token",
        ) => 30,
        (
            "GET",
            "/setup/session" | "/setup/plan" | "/status/:slug/logo" | "/embedded-dashboards/:uuid",
        ) => 60,
        ("GET", "/embedded-dashboards/:uuid/widgets/:wid") => 600,
        _ => return None,
    })
}

pub fn user_limit(method: &str, route: &str) -> Option<(u32, u64)> {
    Some(match (method, route) {
        ("POST", "/setup-tokens") => (10, 3600),
        ("GET", "/setup/drafts") => (60, 60),
        ("POST", "/contact-methods") => (20, 600),
        ("PUT", "/contact-methods/:id") => (30, 600),
        ("POST", "/contact-methods/:id/test") => (10, 600),
        ("POST", "/contact-methods/:id/verify") => (10, 60),
        ("POST", "/contact-methods/:id/resend-code") => (3, 300),
        _ => return None,
    })
}
