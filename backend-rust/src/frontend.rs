use super::*;
use axum::http::header;
include!(concat!(env!("OUT_DIR"), "/assets.rs"));

fn file(name: &str) -> Option<&'static [u8]> {
    ASSETS
        .binary_search_by_key(&name, |(k, _)| *k)
        .ok()
        .map(|i| ASSETS[i].1)
}
/// cmd/run.go's detectContentType.
fn content_type(name: &str) -> &'static str {
    match name.rsplit('.').next().unwrap_or_default() {
        "html" => "text/html; charset=utf-8",
        "css" => "text/css; charset=utf-8",
        "js" => "application/javascript; charset=utf-8",
        "json" => "application/json",
        "png" => "image/png",
        "jpg" | "jpeg" => "image/jpeg",
        "svg" => "image/svg+xml",
        "ico" => "image/x-icon",
        "woff" => "font/woff",
        "woff2" => "font/woff2",
        _ => "application/octet-stream",
    }
}
fn asset(name: &str, bytes: &'static [u8]) -> Response {
    gobind::data(200, content_type(name), bytes)
}
/// appAssetHandler, serveStaticFile and the static file server.
fn routed(name: &str) -> Response {
    let Some(data) = file(name) else {
        return StatusCode::NOT_FOUND.into_response();
    };
    match name {
        "favicon.ico" => gobind::data(200, "image/x-icon", data),
        "robots.txt" => gobind::data(200, "text/plain", data),
        _ => {
            let mut response = asset(name, data);
            let cache = if name.starts_with("_app/immutable/") {
                "public, max-age=31536000, immutable"
            } else {
                "no-cache"
            };
            response
                .headers_mut()
                .insert(header::CACHE_CONTROL, cache.parse().unwrap());
            response
        }
    }
}
fn escaped(s: &str) -> String {
    s.replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;")
        .replace('"', "&#34;")
        .replace('\'', "&#39;")
}
/// Go's path.Clean.
pub fn clean_path(p: &str) -> String {
    let rooted = p.starts_with('/');
    let mut parts: Vec<&str> = vec![];
    for part in p.split('/') {
        match part {
            "" | "." => {}
            ".." if parts.last().is_some_and(|l| *l != "..") => {
                parts.pop();
            }
            ".." if rooted => {}
            part => parts.push(part),
        }
    }
    match (rooted, parts.join("/")) {
        (true, s) => format!("/{s}"),
        (false, s) if s.is_empty() => ".".into(),
        (false, s) => s,
    }
}
/// What net/http's Redirect (gin's c.Redirect) answers: a path is cleaned, and a GET gets a short
/// HTML body.
pub fn redirect(method: &str, status: StatusCode, location: &str) -> Response {
    redirect_bytes(method, status, location.as_bytes())
}
pub fn redirect_bytes(method: &str, status: StatusCode, location: &[u8]) -> Response {
    let mut url = location.to_vec();
    let text = String::from_utf8_lossy(location);
    let host = text.starts_with("//") && !text.starts_with("///");
    if !text.contains("://") && !host {
        let (path, query) = match location.iter().position(|&c| c == b'?') {
            Some(i) => (&location[..i], &location[i..]),
            None => (location, &b""[..]),
        };
        let mut cleaned = clean_path(&String::from_utf8_lossy(path)).into_bytes();
        if path.ends_with(b"/") && !cleaned.ends_with(b"/") {
            cleaned.push(b'/')
        }
        cleaned.extend_from_slice(query);
        url = cleaned;
    }
    let header: Vec<u8> = url
        .iter()
        .flat_map(|&b| match b {
            b'\r' | b'\n' => vec![b' '],
            0..0x80 => vec![b],
            _ => format!("%{b:02x}").into_bytes(),
        })
        .collect();
    let header = header.trim_ascii().to_vec();
    let mut response = status.into_response();
    let headers = response.headers_mut();
    let value = header::HeaderValue::from_bytes(&header).unwrap_or_else(|_| {
        // Go writes a configured URL's other control bytes as they are; the bytes are only
        // header-unsafe, not memory-unsafe. Cargo.toml turns off http's debug check of them.
        unsafe { header::HeaderValue::from_maybe_shared_unchecked(header) }
    });
    headers.insert(header::LOCATION, value);
    if matches!(method, "GET" | "HEAD") {
        headers.insert(
            header::CONTENT_TYPE,
            "text/html; charset=utf-8".parse().unwrap(),
        );
    }
    if method == "GET" {
        let text = status.canonical_reason().unwrap_or_default();
        let mut body = b"<a href=\"".to_vec();
        for &c in &url {
            match c {
                b'&' => body.extend_from_slice(b"&amp;"),
                b'<' => body.extend_from_slice(b"&lt;"),
                b'>' => body.extend_from_slice(b"&gt;"),
                b'"' => body.extend_from_slice(b"&#34;"),
                b'\'' => body.extend_from_slice(b"&#39;"),
                c => body.push(c),
            }
        }
        body.extend_from_slice(format!("\">{text}</a>.\n\n").as_bytes());
        *response.body_mut() = body.into();
    }
    response
}
fn site(app: &App, host: &str) -> Result<Option<(String, String, String)>> {
    if host.is_empty()
        || host.parse::<IpAddr>().is_ok()
        || url::Url::parse(&app.url)
            .ok()
            .is_some_and(|u| u.host_str() == Some(host))
    {
        return Ok(None);
    }
    Ok(app.read()?.query_row("SELECT name,slug,description FROM status_pages WHERE custom_domain=? AND is_public=true",[host],|r|Ok((r.get(0)?,r.get(1)?,r.get(2)?))).optional()?)
}

pub async fn handle(app: Arc<App>, req: Request) -> Result<Response> {
    let (parts, _) = req.into_parts();
    let path = http1::path(&parts);
    let req = Request::from_parts(parts, axum::body::Body::empty());
    let name = path.strip_prefix('/').unwrap_or(&path);
    let accept = req
        .headers()
        .get(header::ACCEPT)
        .and_then(|v| v.to_str().ok())
        .unwrap_or_default();
    if routes::site(req.method().as_str(), &path) && !name.starts_with("assets/") {
        return Ok(routed(name));
    }
    if name.starts_with("api")
        || (accept.contains("application/json")
            && !accept.contains("text/html")
            && !accept.contains("*/*"))
    {
        return Err(err(404, "Not found"));
    }
    if !name.ends_with(".html")
        && let Some(data) = file(name)
    {
        return Ok(asset(name, data));
    }
    let host = req
        .headers()
        .get(header::HOST)
        .and_then(|v| v.to_str().ok())
        .unwrap_or_default()
        .split(':')
        .next()
        .unwrap_or_default()
        .trim_end_matches('.')
        .to_ascii_lowercase();
    let status = crate::blocking(move || site(&app, &host)).await??;
    if let Some((title, slug, description)) = status {
        if path != "/" {
            return Ok(redirect(req.method().as_str(), StatusCode::FOUND, "/"));
        }
        let title = escaped(&title) + " status";
        let mut tags = format!(
            r#"<meta name="traceway-status-slug" content="{}"><meta property="og:title" content="{title}">"#,
            escaped(&slug)
        );
        if !description.is_empty() {
            let description = escaped(&description);
            tags.push_str(&format!(r#"<meta name="description" content="{description}"><meta property="og:description" content="{description}">"#));
        }
        let html = std::str::from_utf8(file("index.html").ok_or(err(404, "Not found"))?)
            .map_err(internal)?
            .replacen(
                "<title>Traceway</title>",
                &format!("<title>{title}</title>"),
                1,
            )
            .replacen("</head>", &(tags + "</head>"), 1);
        let mut response = gobind::data(200, "text/html; charset=utf-8", html);
        response.headers_mut().insert(
            header::CONTENT_SECURITY_POLICY,
            axum::http::HeaderValue::from_static("base-uri 'self'; form-action 'self'"),
        );
        return Ok(response);
    }
    if name == "embed/dashboard" {
        return Ok(file("embed/dashboard.html")
            .map(|d| asset("embed/dashboard.html", d))
            .unwrap_or_else(|| StatusCode::NOT_FOUND.into_response()));
    }
    if let Some(data) = file(name) {
        return Ok(asset(name, data));
    }
    Ok(asset(
        "index.html",
        file("index.html").ok_or(err(404, "Not found"))?,
    ))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn redirect_keeps_control_bytes() {
        let r = redirect("GET", StatusCode::FOUND, "http://a.test/x\x01y\ny\u{e9}");
        assert_eq!(
            r.headers()[header::LOCATION].as_bytes(),
            b"http://a.test/x\x01y y%c3%a9"
        );
    }
}
