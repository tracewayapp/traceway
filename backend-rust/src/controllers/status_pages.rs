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
use rusqlite::{OptionalExtension, params};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use url::Url;

use crate::{
    Connection, Row,
    app::App,
    db::dialect::EDIT_LOCK,
    error::{Result, err, internal, validation},
    middleware::{
        auth::Identity,
        endpoint::{Role, allow},
        extract::{self, Body, Raw},
    },
    models::name::Name,
    storage,
    time::{date, display_date, stamp},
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

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct StatusPage {
    pub id: i64,
    pub organization_id: i64,
    slug: String,
    pub name: String,
    is_public: bool,
    pub check_ids: Value,
    pub description: String,
    pub logo_key: String,
    custom_domain: String,
    created_at: String,
    updated_at: String,
}

impl StatusPage {
    pub fn read(row: &Row) -> rusqlite::Result<Self> {
        Ok(Self {
            id: row.get("id")?,
            organization_id: row.get("organization_id")?,
            slug: row.get("slug")?,
            name: row.get("name")?,
            is_public: row.get("is_public")?,
            check_ids: row.get("check_ids")?,
            description: row.get("description")?,
            logo_key: row.get("logo_key")?,
            custom_domain: row.get("custom_domain")?,
            created_at: display_date(row.get("created_at")?),
            updated_at: display_date(row.get("updated_at")?),
        })
    }

    pub fn find(db: &Connection, org: i64, id: i64) -> Result<Self> {
        Self::select(db, org, id, "")
    }

    fn lock(tx: &Connection, org: i64, id: i64) -> Result<Self> {
        Self::select(tx, org, id, EDIT_LOCK)
    }

    fn select(db: &Connection, org: i64, id: i64, lock: &str) -> Result<Self> {
        db.query_row(
            &format!("SELECT * FROM status_pages WHERE organization_id=? AND id=?{lock}"),
            [org, id],
            Self::read,
        )
        .optional()?
        .ok_or_else(|| err(404, "Status page not found"))
    }

    /// The monitors on the page, in their order.
    pub fn checks(&self) -> impl Iterator<Item = i64> {
        let ids = self.check_ids.as_array();
        ids.into_iter().flatten().filter_map(Value::as_i64)
    }

    /// The time to store with a change. Clients tell versions apart by it, so it always moves on.
    fn next_revision(&self) -> Result<String> {
        let previous = date(&self.updated_at)?;
        let next = previous + TimeDelta::microseconds(1);
        Ok(stamp(next.max(Utc::now()).trunc_subsecs(6)))
    }

    /// Refuses a change that was made to another version than this one.
    fn expect(&self, version: &str, user: &Identity) -> Result<()> {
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
        if version != date(&self.updated_at)? {
            return Err(err(
                409,
                "Status page changed since it was read. List status pages again and review the changes before saving.",
            ));
        }
        Ok(())
    }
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
        let mut own = tx.prepare(
            "SELECT 1 FROM synthetic_checks c JOIN projects p ON p.id=c.project_id
            WHERE p.organization_id=? AND c.id=?",
        )?;
        for check in &self.check_ids {
            if !own.exists([org, *check])? {
                return Err(validation(
                    "One of the selected checks does not belong to this organization.",
                ));
            }
        }
        let slug = params![self.slug, id];
        if tx
            .prepare("SELECT 1 FROM status_pages WHERE slug=? AND id<>?")?
            .exists(slug)?
        {
            return Err(validation("This slug is already taken."));
        }
        let domain = params![self.custom_domain, id];
        if !self.custom_domain.is_empty()
            && tx
                .prepare("SELECT 1 FROM status_pages WHERE custom_domain=? AND id<>?")?
                .exists(domain)?
        {
            return Err(validation(
                "This custom domain is already used by another status page.",
            ));
        }
        Ok(())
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
    let pages = app
        .read()?
        .prepare("SELECT * FROM status_pages WHERE organization_id=? ORDER BY name,id")?
        .query_map([org], StatusPage::read)?
        .collect::<rusqlite::Result<Vec<_>>>()?;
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
    let id = tx.query_row(
        "INSERT INTO status_pages(organization_id,slug,name,is_public,check_ids,description,custom_domain,
            created_at,updated_at)
        VALUES(?,?,?,?,?,?,?,?,?8) RETURNING id",
        params![
            org,
            input.slug,
            input.name.as_str(),
            input.is_public,
            json!(input.check_ids),
            input.description,
            input.custom_domain,
            stamp(Utc::now().trunc_subsecs(6))
        ],
        |row| row.get(0),
    )?;
    let page = StatusPage::find(&tx, org, id)?;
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
    let old = StatusPage::lock(&tx, org, id)?;
    old.expect(&input.expected_updated_at, &user)?;
    input.check(&own_hosts(&Url::parse(&app.url).ok(), &headers))?;
    input.check_references(&tx, org, id)?;
    tx.execute(
        "UPDATE status_pages SET slug=?,name=?,is_public=?,check_ids=?,description=?,custom_domain=?,
        updated_at=? WHERE id=?",
        params![
            input.slug,
            input.name.as_str(),
            input.is_public,
            json!(input.check_ids),
            input.description,
            input.custom_domain,
            old.next_revision()?,
            id
        ],
    )?;
    let page = StatusPage::find(&tx, org, id)?;
    tx.commit()?;
    Ok(Json(page))
}

fn delete(State(app): State<Arc<App>>, Path((org, id)): Path<(i64, i64)>) -> Result<Json<Value>> {
    let deleted = app.db()?.execute(
        "DELETE FROM status_pages WHERE organization_id=? AND id=?",
        [org, id],
    )?;
    if deleted == 0 {
        return Err(err(404, "Status page not found"));
    }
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
    StatusPage::find(&*app.read()?, org, id)?;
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
    let old = StatusPage::lock(&tx, org, id)?;
    tx.execute(
        "UPDATE status_pages SET logo_key=?,updated_at=? WHERE id=?",
        params![key, old.next_revision()?, id],
    )?;
    let page = StatusPage::find(&tx, org, id)?;
    tx.commit()?;
    Ok(Json(page))
}
