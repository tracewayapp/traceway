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
pub fn redirect_or_missing(req: &Request) -> Result<Response> {
    let uri = req.uri();
    let method = req.method().as_str();
    if let Some(path) = uri
        .path()
        .strip_prefix("/api")
        .and_then(|p| p.strip_suffix('/'))
        && pattern(method, path).is_some()
    {
        let mut to = format!("/api{path}");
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
            to = format!("{kept}/{to}");
        }
        if let Some(q) = uri.query() {
            to.push('?');
            to.push_str(q)
        }
        let status = if method == "GET" {
            StatusCode::MOVED_PERMANENTLY
        } else {
            StatusCode::TEMPORARY_REDIRECT
        };
        return Ok(frontend::redirect(method, status, &to));
    }
    Err(err(404, "Not found"))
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
