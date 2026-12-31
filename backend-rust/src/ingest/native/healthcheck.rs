//! Requests of load balancers and orchestrators, which a project can leave out.

use std::borrow::Cow;

const PATHS: [&str; 15] = [
    "/health",
    "/healthz",
    "/healthcheck",
    "/health-check",
    "/health_check",
    "/ping",
    "/livez",
    "/readyz",
    "/live",
    "/ready",
    "/alive",
    "/up",
    "/heartbeat",
    "/status",
    "/ht",
];

/// Whether `endpoint`, a method and a path, is a health check: a well-known one, or one of the
/// project's own `patterns`, which may start and end with a `*`.
pub fn is_healthcheck(endpoint: &str, patterns: &[String]) -> bool {
    let Some(("GET" | "HEAD", path)) = endpoint.split_once(' ') else {
        return false;
    };
    is_healthcheck_path(path, patterns)
}

/// The same for the path of a `GET` or `HEAD` request.
pub fn is_healthcheck_path(path: &str, patterns: &[String]) -> bool {
    let path = path.trim().trim_end_matches('/');
    let is_lower = path
        .bytes()
        .all(|b| b.is_ascii() && !b.is_ascii_uppercase());
    let path: Cow<str> = match is_lower {
        true => path.into(),
        false => path.to_lowercase().into(),
    };
    PATHS.contains(&&*path)
        || path.ends_with("/health")
        || path.starts_with("/actuator/health/")
        || patterns.iter().any(|pattern| matches(pattern, &path))
}

fn matches(pattern: &str, path: &str) -> bool {
    let pattern = pattern.trim().to_lowercase();
    let text = pattern.trim_matches('*');
    if text.is_empty() {
        return false;
    }
    match (pattern.starts_with('*'), pattern.ends_with('*')) {
        (true, true) => path.contains(text),
        (true, false) => path.ends_with(text),
        (false, true) => path.starts_with(text),
        (false, false) => path == text.trim_end_matches('/'),
    }
}

#[cfg(test)]
mod tests {
    use super::is_healthcheck;

    #[test]
    fn patterns_match_at_their_open_ends() {
        let patterns = ["/internal/*", "*.probe", "*warm*", "/Exact/", "*", " "].map(String::from);
        for (endpoint, want) in [
            ("GET /health", true),
            ("HEAD /api/health/", true),
            ("GET /actuator/health/liveness", true),
            ("POST /health", false),
            ("GET /internal/x", true),
            ("GET /x.probe", true),
            ("GET /a/warmup", true),
            ("GET /exact", true),
            ("GET /orders", false),
            ("GET", false),
        ] {
            assert_eq!(is_healthcheck(endpoint, &patterns), want, "{endpoint}");
        }
    }
}
