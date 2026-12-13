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
        if let Some(q) = uri.query() {
            to.push('?');
            to.push_str(q)
        }
        let status = if method == "GET" {
            StatusCode::MOVED_PERMANENTLY
        } else {
            StatusCode::TEMPORARY_REDIRECT
        };
        return Ok((status, [("location", to)]).into_response());
    }
    Err(err(404, "Not found"))
}

pub fn cors(path: &str) -> Option<&'static str> {
    match path {
        "/api/auth/device/authorize"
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
