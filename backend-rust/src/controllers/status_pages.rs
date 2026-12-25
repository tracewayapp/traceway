//! Status pages as organization admins edit them.

use std::sync::{Arc, LazyLock};

use axum::{
    Json, Router,
    extract::{Path, State},
    http::{HeaderMap, StatusCode, header},
    routing::{get, post, put},
};
use chrono::{DateTime, SubsecRound, TimeDelta, Utc};
use regex::Regex;
use serde::Deserialize;
use serde_json::{Value, json};
use url::Url;

use super::public_status;
use crate::{
    Connection,
    app::App,
    error::{Result, err, internal, validation},
    middleware::{
        auth::Identity,
        endpoint::{Role, allow},
        extract::{self, Body, Raw},
    },
    models::{name::Name, status_page::StatusPage},
    repositories::transactional::{
        status_pages::{self, Settings},
        synthetic_checks,
    },
    storage,
    time::{date, stamp},
};

const MAX_LOGO: usize = 1 << 20;

static SLUG: LazyLock<Regex> =
    LazyLock::new(|| Regex::new("^[a-z0-9][a-z0-9-]{1,58}[a-z0-9]$").expect("a valid pattern"));

static DOMAIN: LazyLock<Regex> = LazyLock::new(|| {
    let label = "[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?";
    Regex::new(&format!(r"^{label}(\.{label})+$")).expect("a valid pattern")
});

pub fn routes() -> Router<Arc<App>> {
    use Role::{Admin, Member};
    Router::new()
        .route(
            "/api/organizations/{organizationId}/status-pages",
            get(allow(Member, list).agents_read()).post(allow(Admin, create).agents_write()),
        )
        .route(
            "/api/organizations/{organizationId}/status-pages/{id}",
            put(allow(Admin, update).agents_write()).delete(allow(Admin, delete).agents_write()),
        )
        .route(
            "/api/organizations/{organizationId}/status-pages/{id}/logo",
            post(allow(Admin, upload_logo)),
        )
}

/// The page, or a 404.
fn found(page: Option<StatusPage>) -> Result<StatusPage> {
    page.ok_or_else(|| err(404, "Status page not found"))
}

pub fn find(db: &Connection, org: i64, id: i64) -> Result<StatusPage> {
    found(status_pages::find(db, org, id)?)
}

fn lock(tx: &Connection, org: i64, id: i64) -> Result<StatusPage> {
    found(status_pages::lock(tx, org, id)?)
}

/// The time to store with a change. Clients tell versions apart by it, so it always moves on.
fn next_revision(page: &StatusPage) -> Result<String> {
    let previous = date(&page.updated_at)?;
    let next = previous + TimeDelta::microseconds(1);
    Ok(stamp(next.max(Utc::now()).trunc_subsecs(6)))
}

/// Refuses a change that was made to another version than this one.
fn expect_version(page: &StatusPage, version: &str, user: &Identity) -> Result<()> {
    if version.is_empty() {
        if user.kind == "session" {
            return Ok(());
        }
        return Err(validation(
            "expectedUpdatedAt is required for agent updates. Use updatedAt from the status page list.",
        ));
    }
    let version = DateTime::parse_from_rfc3339(version)
        .map_err(|_| validation("expectedUpdatedAt must be an RFC3339 timestamp."))?;
    if version != date(&page.updated_at)? {
        return Err(err(
            409,
            "Status page changed since it was read. List status pages again and review the changes before saving.",
        ));
    }
    Ok(())
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Edit {
    #[serde(default)]
    name: Name,
    #[serde(default)]
    slug: String,
    #[serde(default)]
    is_public: bool,
    #[serde(default)]
    check_ids: Vec<i64>,
    #[serde(default)]
    description: String,
    #[serde(default)]
    custom_domain: String,
    /// The version the change was made to.
    #[serde(default)]
    expected_updated_at: String,
}

impl Edit {
    fn normalized(mut self) -> Self {
        self.slug = self.slug.trim().to_lowercase();
        self.custom_domain = self.custom_domain.trim().to_lowercase();
        self.description = self.description.trim().to_owned();
        self
    }

    /// `hosts` are those Traceway itself is reached at.
    fn check(&self, hosts: &[&str]) -> Result<()> {
        self.name.check()?;
        if !SLUG.is_match(&self.slug) {
            return Err(validation(
                "Slug must be 3-60 characters of lowercase letters, digits, and hyphens.",
            ));
        }
        if self.check_ids.is_empty() {
            return Err(validation("Select at least one check."));
        }
        if self.check_ids.len() > 50 {
            return Err(validation("A status page can show at most 50 checks."));
        }
        if self.description.len() > 500 {
            return Err(validation("Description must be 500 characters or fewer."));
        }
        let domain = self.custom_domain.as_str();
        if domain.is_empty() {
            return Ok(());
        }
        if !DOMAIN.is_match(domain) {
            return Err(validation(
                "Custom domain must be a bare hostname like status.example.com (no scheme or path).",
            ));
        }
        if hosts.iter().any(|host| host.eq_ignore_ascii_case(domain)) {
            return Err(validation(
                "Custom domain must not be the host Traceway itself is served on.",
            ));
        }
        Ok(())
    }

    /// `id` is that of the page, or 0 for a new one.
    fn check_references(&self, tx: &Connection, org: i64, id: i64) -> Result<()> {
        if !synthetic_checks::belong_to(tx, org, &self.check_ids)? {
            return Err(validation(
                "One of the selected checks does not belong to this organization.",
            ));
        }
        status_pages::lock_addresses(tx)?;
        if status_pages::slug_taken(tx, &self.slug, id)? {
            return Err(validation("This slug is already taken."));
        }
        let domain = self.custom_domain.as_str();
        if !domain.is_empty() && status_pages::domain_taken(tx, domain, id)? {
            return Err(validation(
                "This custom domain is already used by another status page.",
            ));
        }
        Ok(())
    }

    fn settings(&self) -> Settings<'_> {
        Settings {
            slug: &self.slug,
            name: self.name.as_str(),
            is_public: self.is_public,
            check_ids: &self.check_ids,
            description: &self.description,
            custom_domain: &self.custom_domain,
        }
    }
}

/// The hosts of the dashboard: the configured one, and the one this admin uses.
fn own_hosts<'a>(url: &'a Option<Url>, headers: &'a HeaderMap) -> Vec<&'a str> {
    let configured = url.as_ref().and_then(Url::host_str);
    let current = extract::text(headers, header::HOST.as_str());
    let current = current.split(':').next().unwrap_or_default();
    configured.into_iter().chain([current]).collect()
}

fn list(State(app): State<Arc<App>>, Path(org): Path<i64>) -> Result<Json<Value>> {
    let pages = status_pages::list(&*app.read()?, org)?;
    Ok(Json(json!({"statusPages": pages})))
}

fn create(
    State(app): State<Arc<App>>,
    Path(org): Path<i64>,
    headers: HeaderMap,
    Body(input): Body<Edit>,
) -> Result<(StatusCode, Json<StatusPage>)> {
    let input = input.normalized();
    input.check(&own_hosts(&Url::parse(&app.url).ok(), &headers))?;
    let mut db = app.db()?;
    let tx = db.transaction()?;
    input.check_references(&tx, org, 0)?;
    let at = stamp(Utc::now().trunc_subsecs(6));
    let id = status_pages::insert(&tx, org, &input.settings(), &at)?;
    let page = find(&tx, org, id)?;
    tx.commit()?;
    Ok((StatusCode::CREATED, Json(page)))
}

fn update(
    State(app): State<Arc<App>>,
    user: Identity,
    Path((org, id)): Path<(i64, i64)>,
    headers: HeaderMap,
    Body(input): Body<Edit>,
) -> Result<Json<StatusPage>> {
    let input = input.normalized();
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let old = lock(&tx, org, id)?;
    expect_version(&old, &input.expected_updated_at, &user)?;
    input.check(&own_hosts(&Url::parse(&app.url).ok(), &headers))?;
    input.check_references(&tx, org, id)?;
    status_pages::update(&tx, id, &input.settings(), &next_revision(&old)?)?;
    let page = find(&tx, org, id)?;
    tx.commit()?;
    public_status::changed(&app, [&old, &page]);
    Ok(Json(page))
}

fn delete(State(app): State<Arc<App>>, Path((org, id)): Path<(i64, i64)>) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let page = lock(&tx, org, id)?;
    status_pages::delete(&tx, org, id)?;
    tx.commit()?;
    public_status::changed(&app, [&page]);
    Ok(Json(json!({"deleted": true})))
}

/// The type of a logo, which is told by its content. An SVG could carry a script.
pub fn image_type(bytes: &[u8]) -> Option<&'static str> {
    if bytes.starts_with(b"\x89PNG\r\n\x1a\n") {
        Some("image/png")
    } else if bytes.starts_with(b"\xff\xd8\xff") {
        Some("image/jpeg")
    } else {
        None
    }
}

fn upload_logo(
    State(app): State<Arc<App>>,
    Path((org, id)): Path<(i64, i64)>,
    Raw(logo): Raw,
) -> Result<Json<StatusPage>> {
    find(&*app.read()?, org, id)?;
    if logo.len() > MAX_LOGO {
        return Err(validation("The logo must be 1MB or smaller."));
    }
    if image_type(&logo).is_none() {
        return Err(validation("The logo must be a PNG or JPEG image."));
    }
    // Before the transaction, because the object storage takes its time.
    let key = format!("statuspages/{id}/logo");
    storage::write(&key, &logo).map_err(internal)?;
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let old = lock(&tx, org, id)?;
    status_pages::set_logo(&tx, id, &key, &next_revision(&old)?)?;
    let page = find(&tx, org, id)?;
    tx.commit()?;
    public_status::changed(&app, [&page]);
    Ok(Json(page))
}
