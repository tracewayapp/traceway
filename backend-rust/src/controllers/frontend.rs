//! The dashboard's files, and the public status pages served on domains of their own.

use std::{net::IpAddr, sync::Arc};

use axum::{
    extract::Request,
    http::{HeaderMap, Method, StatusCode, header},
    response::{Html, IntoResponse, Response},
};
use percent_encoding::percent_decode_str;
use rusqlite::OptionalExtension;

use crate::{
    app::App,
    error::{Error, Result, err, internal},
    middleware::extract::text,
    scope::blocking,
};

include!(concat!(env!("OUT_DIR"), "/assets.rs"));

const UNCHANGING: &str = "public, max-age=31536000, immutable";

fn file(name: &str) -> Option<&'static [u8]> {
    let index = ASSETS.binary_search_by_key(&name, |(name, _)| *name).ok()?;
    Some(ASSETS[index].1)
}

fn content_type(name: &str) -> &'static str {
    match name.rsplit('.').next().unwrap_or_default() {
        "html" => "text/html; charset=utf-8",
        "css" => "text/css; charset=utf-8",
        "js" => "application/javascript; charset=utf-8",
        "txt" => "text/plain; charset=utf-8",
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

fn asset(name: &str) -> Option<Response> {
    let bytes = file(name)?;
    let mut response = ([(header::CONTENT_TYPE, content_type(name))], bytes).into_response();
    // The build puts a hash of the content into these names.
    if name.starts_with("_app/immutable/") {
        response.headers_mut().insert(
            header::CACHE_CONTROL,
            header::HeaderValue::from_static(UNCHANGING),
        );
    } else if name.starts_with("_app/") {
        response.headers_mut().insert(
            header::CACHE_CONTROL,
            header::HeaderValue::from_static("no-cache"),
        );
    }
    Some(response)
}

fn missing() -> Error {
    err(404, "Not found")
}

pub async fn handle(app: Arc<App>, request: Request) -> Result<Response> {
    if !matches!(*request.method(), Method::GET | Method::HEAD) || wants_json(request.headers()) {
        return Err(missing());
    }
    let path = percent_decode_str(request.uri().path()).decode_utf8_lossy();
    let name = path.trim_start_matches('/');
    if name.starts_with("_app/") {
        // An app shell in place of a script would hide that the script is gone.
        return Ok(asset(name).unwrap_or_else(|| StatusCode::NOT_FOUND.into_response()));
    }
    if !name.ends_with(".html")
        && let Some(asset) = asset(name)
    {
        return Ok(asset);
    }
    let host = host(request.headers());
    if let Some(page) = blocking(move || StatusPage::at(&app, &host)).await?? {
        return if path == "/" {
            page.render()
        } else {
            Ok((StatusCode::FOUND, [(header::LOCATION, "/")]).into_response())
        };
    }
    match name {
        // This page may be framed, so it never falls back to the dashboard, which may not.
        "embed/dashboard" => {
            Ok(asset("embed/dashboard.html")
                .unwrap_or_else(|| StatusCode::NOT_FOUND.into_response()))
        }
        name => asset(name)
            .or_else(|| asset("index.html"))
            .ok_or_else(missing),
    }
}

/// A request for the API that went to a path the server does not have.
fn wants_json(headers: &HeaderMap) -> bool {
    let accept = text(headers, header::ACCEPT);
    accept.contains("application/json") && !accept.contains("text/html") && !accept.contains("*/*")
}

fn host(headers: &HeaderMap) -> String {
    let host = text(headers, header::HOST).split(':').next();
    let host = host.unwrap_or_default().trim_end_matches('.');
    host.to_ascii_lowercase()
}

/// A public status page that has a domain of its own.
struct StatusPage {
    name: String,
    slug: String,
    description: String,
}

impl StatusPage {
    fn at(app: &App, host: &str) -> Result<Option<Self>> {
        let own = url::Url::parse(&app.url);
        let own = own.is_ok_and(|url| url.host_str() == Some(host));
        if host.is_empty() || own || host.parse::<IpAddr>().is_ok() {
            return Ok(None);
        }
        let page = app
            .read()?
            .query_row(
                "SELECT name,slug,description FROM status_pages
                 WHERE custom_domain=? AND is_public=true",
                [host],
                |row| {
                    Ok(Self {
                        name: row.get(0)?,
                        slug: row.get(1)?,
                        description: row.get(2)?,
                    })
                },
            )
            .optional()?;
        Ok(page)
    }

    /// The dashboard's shell, told which page to show, with what a link preview needs.
    fn render(&self) -> Result<Response> {
        let shell = file("index.html").ok_or_else(missing)?;
        let shell = std::str::from_utf8(shell).map_err(internal)?;
        let title = escaped(&self.name) + " status";
        let slug = escaped(&self.slug);
        let mut tags = format!(
            r#"<meta name="traceway-status-slug" content="{slug}"><meta property="og:title" content="{title}">"#
        );
        if !self.description.is_empty() {
            let description = escaped(&self.description);
            tags += &format!(
                r#"<meta name="description" content="{description}"><meta property="og:description" content="{description}">"#
            );
        }
        let html = shell
            .replacen(
                "<title>Traceway</title>",
                &format!("<title>{title}</title>"),
                1,
            )
            .replacen("</head>", &(tags + "</head>"), 1);
        let policy = [(
            header::CONTENT_SECURITY_POLICY,
            crate::middleware::security_headers::FRAMED_ANYWHERE,
        )];
        Ok((policy, Html(html)).into_response())
    }
}

fn escaped(text: &str) -> String {
    text.replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;")
        .replace('"', "&#34;")
        .replace('\'', "&#39;")
}
