//! How a person wants to be paged: their contact methods, and the order in which those are tried.

use std::{sync::Arc, time::Duration};

use axum::{
    Json, Router,
    extract::{Path, State},
    http::StatusCode,
    routing::{get, post, put},
};
use rusqlite::{OptionalExtension, params};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

use super::verification::{self, Outcome};
use crate::{
    Connection, Row,
    app::App,
    auth::Identity,
    error::{Result, err, validation},
    http::{
        endpoint::{Role, allow},
        extract::Body,
    },
    json::{object, same},
    monitor::{
        OUTBOX,
        adapters::{
            Adapter,
            sms::{self, Sms},
        },
        delivery::{self, Purpose},
        mail, network,
    },
    time::{display_date, now},
};

const MAX_EMAIL: usize = 254;
const MAX_STEPS: usize = 10;

pub fn routes() -> Router<Arc<App>> {
    use Role::User;
    let minutes = |minutes: u64| Duration::from_secs(60 * minutes);
    Router::new()
        .route(
            "/api/contact-methods",
            get(allow(User, list).agents_read())
                .post(allow(User, create).agents_write().per_user(20, minutes(10))),
        )
        .route(
            "/api/contact-methods/{id}",
            put(allow(User, update).agents_write().per_user(30, minutes(10)))
                .delete(allow(User, delete).agents_write()),
        )
        .route(
            "/api/contact-methods/{id}/test",
            post(allow(User, test).agents_write().per_user(10, minutes(10))),
        )
        .route(
            "/api/contact-methods/{id}/verify",
            post(allow(User, verify).agents_write().per_user(10, minutes(1))),
        )
        .route(
            "/api/contact-methods/{id}/resend-code",
            post(
                allow(User, resend_code)
                    .agents_write()
                    .per_user(3, minutes(5)),
            ),
        )
        .route(
            "/api/user-notification-rules",
            get(allow(User, chains).agents_read()).put(allow(User, set_chains).agents_write()),
        )
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ContactMethod {
    pub id: i64,
    user_id: i64,
    pub method_type: String,
    config: Value,
    enabled: bool,
    verified: bool,
    created_at: String,
}

/// The settings of an email method. Without an address it is that of the account.
#[derive(Default, Deserialize)]
#[serde(default)]
struct Email {
    email: String,
}

impl ContactMethod {
    fn read(row: &Row) -> rusqlite::Result<Self> {
        Ok(Self {
            id: row.get("id")?,
            user_id: row.get("user_id")?,
            method_type: row.get("method_type")?,
            config: row.get("config")?,
            enabled: row.get("enabled")?,
            verified: row.get("verified")?,
            created_at: display_date(row.get("created_at")?),
        })
    }

    pub fn of(db: &Connection, user: i64) -> Result<Vec<Self>> {
        Ok(db
            .prepare("SELECT * FROM user_contact_methods WHERE user_id=? ORDER BY id")?
            .query_map([user], Self::read)?
            .collect::<rusqlite::Result<_>>()?)
    }

    fn find(db: &Connection, user: i64, id: i64) -> Result<Self> {
        db.query_row(
            "SELECT * FROM user_contact_methods WHERE user_id=? AND id=?",
            [user, id],
            Self::read,
        )
        .optional()?
        .ok_or_else(|| err(404, "Contact method not found"))
    }

    fn is_sms(&self) -> bool {
        self.method_type == "sms"
    }

    /// Whether a page can go out this way now.
    pub fn usable(&self) -> bool {
        self.enabled && self.verified && (!self.is_sms() || sms::enabled())
    }

    fn phone(&self) -> Sms {
        object(&self.config).unwrap_or_default()
    }

    fn email(&self) -> String {
        object::<Email>(&self.config).unwrap_or_default().email
    }

    /// The settings to send with. `account` is the address of the account.
    pub fn delivery_config(&self, account: &str) -> Value {
        if self.method_type != "email" {
            return self.config.clone();
        }
        let own = self.email();
        json!({"recipients": [if own.is_empty() { account } else { &own }]})
    }

    /// What the delivery log calls it. An address the owner typed in is not for everybody to read.
    pub fn target(&self, account: &str, name: &str) -> String {
        match self.method_type.as_str() {
            "email" => match self.email().as_str() {
                "" => format!("{account} (email)"),
                own => format!("{} (email)", masked(own)),
            },
            "sms" => {
                let number = self.phone().phone_number;
                let end = number.ceil_char_boundary(number.len().saturating_sub(4));
                match end {
                    0 => "*** (sms)".into(),
                    _ => format!("***{} (sms)", &number[end..]),
                }
            }
            kind => format!("{name} ({kind})"),
        }
    }
}

fn masked(email: &str) -> String {
    match email.rfind('@') {
        None | Some(0) => email.into(),
        Some(at) => {
            let first: String = email.chars().take(1).collect();
            format!("{first}***{}", &email[at..])
        }
    }
}

/// Looks up the host of a webhook, so it must not run inside a transaction.
fn check(kind: &str, config: &Value) -> Result<()> {
    if !matches!(kind, "email" | "slack" | "pushover" | "telegram" | "sms") {
        return Err(validation(
            "Method type must be one of: email, slack, pushover, telegram, sms.",
        ));
    }
    if kind == "email" {
        let Email { email } =
            object(config).map_err(|_| validation("Invalid email configuration."))?;
        if email.len() > MAX_EMAIL {
            return Err(validation("The email address is too long."));
        }
        if !email.is_empty() && mail::Config::to(&email).validate().is_err() {
            return Err(validation("The email address is not valid."));
        }
        return Ok(());
    }
    if let Some(adapter) = Adapter::read(kind, config) {
        adapter?.validate()?;
    }
    if kind == "slack" {
        let url = config["webhookUrl"].as_str().unwrap_or_default();
        network::outbound(url)?;
    }
    Ok(())
}

fn list(State(app): State<Arc<App>>, user: Identity) -> Result<Json<Value>> {
    let methods = ContactMethod::of(&*app.read()?, user.id)?;
    Ok(Json(
        json!({"methods": methods, "smsEnabled": sms::enabled()}),
    ))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Edit {
    #[serde(default)]
    method_type: String,
    config: Option<Value>,
    enabled: Option<bool>,
}

fn create(
    State(app): State<Arc<App>>,
    user: Identity,
    Body(input): Body<Edit>,
) -> Result<(StatusCode, Json<ContactMethod>)> {
    let kind = input.method_type.as_str();
    let config = input.config.unwrap_or_else(|| json!({}));
    if kind == "sms" && !sms::enabled() {
        return Err(validation(sms::UNAVAILABLE));
    }
    check(kind, &config)?;
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let known = ContactMethod::of(&tx, user.id)?;
    let same = |method: &ContactMethod| method.method_type == kind && same(&method.config, &config);
    if known.iter().any(same) {
        return Err(validation("You already have this contact method."));
    }
    let id = tx.query_row(
        "INSERT INTO user_contact_methods(user_id,method_type,config,enabled,created_at,verified)
        VALUES(?,?,?,?,?,true) RETURNING id",
        params![
            user.id,
            kind,
            config.to_string(),
            input.enabled.unwrap_or(true),
            now()
        ],
        |row| row.get(0),
    )?;
    if kind == "sms" {
        let phone = object(&config).unwrap_or_default();
        verification::begin(&app, &tx, id, &phone)?;
    }
    let method = ContactMethod::find(&tx, user.id, id)?;
    tx.commit()?;
    OUTBOX.notify();
    Ok((StatusCode::CREATED, Json(method)))
}

fn update(
    State(app): State<Arc<App>>,
    user: Identity,
    Path(id): Path<i64>,
    Body(input): Body<Edit>,
) -> Result<Json<ContactMethod>> {
    let old = ContactMethod::find(&*app.read()?, user.id, id)?;
    let kind = match input.method_type.as_str() {
        "" => old.method_type.as_str(),
        kind => kind,
    };
    let changed = kind != old.method_type;
    let config = input.config.as_ref().unwrap_or(&old.config);
    if changed || input.config.is_some() {
        check(kind, config)?;
    }
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let old = ContactMethod::find(&tx, user.id, id)?;
    let phone: Sms = object(config).unwrap_or_default();
    let new_number = kind == "sms" && (changed || phone.phone_number != old.phone().phone_number);
    if new_number && !sms::enabled() {
        return Err(validation(sms::UNAVAILABLE));
    }
    let verified = kind != "sms" || (!new_number && old.verified);
    tx.execute(
        "UPDATE user_contact_methods SET method_type=?,config=?,enabled=?,verified=? WHERE id=?",
        params![
            kind,
            config.to_string(),
            input.enabled.unwrap_or(old.enabled),
            verified,
            id
        ],
    )?;
    if old.is_sms() && kind != "sms" {
        delivery::cancel(&tx, Purpose::Verification { method: id })?;
    }
    if new_number {
        verification::begin(&app, &tx, id, &phone)?;
    }
    let method = ContactMethod::find(&tx, user.id, id)?;
    tx.commit()?;
    OUTBOX.notify();
    Ok(Json(method))
}

fn delete(State(app): State<Arc<App>>, user: Identity, Path(id): Path<i64>) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    ContactMethod::find(&tx, user.id, id)?;
    delivery::cancel(&tx, Purpose::Verification { method: id })?;
    tx.execute("DELETE FROM user_contact_methods WHERE id=?", [id])?;
    tx.commit()?;
    Ok(Json(json!({"message": "Contact method deleted"})))
}

fn test(State(app): State<Arc<App>>, user: Identity, Path(id): Path<i64>) -> Result<Json<Value>> {
    let method = ContactMethod::find(&*app.read()?, user.id, id)?;
    if method.is_sms() && !sms::enabled() {
        return Err(validation(sms::UNAVAILABLE));
    }
    if !method.verified {
        return Err(validation("Verify this phone number before testing it."));
    }
    delivery::test(&method.method_type, &method.delivery_config(&user.email))
}

#[derive(Deserialize)]
struct Code {
    #[serde(default)]
    code: String,
}

fn verify(
    State(app): State<Arc<App>>,
    user: Identity,
    Path(id): Path<i64>,
    Body(input): Body<Code>,
) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    ContactMethod::find(&tx, user.id, id)?;
    let outcome = verification::check(&tx, id, input.code.trim())?;
    tx.commit()?;
    match outcome {
        Outcome::Verified => Ok(Json(json!({"verified": true}))),
        Outcome::Refused(reason) => Err(validation(reason)),
    }
}

fn resend_code(
    State(app): State<Arc<App>>,
    user: Identity,
    Path(id): Path<i64>,
) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let method = ContactMethod::find(&tx, user.id, id)?;
    if !method.is_sms() {
        return Err(validation("Only phone numbers need verification."));
    }
    if method.verified {
        return Err(validation("This phone number is already verified."));
    }
    verification::begin(&app, &tx, id, &method.phone())?;
    tx.commit()?;
    OUTBOX.notify();
    Ok(Json(json!({"message": "Verification code sent"})))
}

/// A step of a chain: which method, and how long after the page.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Step {
    id: i64,
    pub contact_method_id: i64,
    pub delay_minutes: i64,
}

/// The steps for pages of an urgency, `high` or `low`.
pub fn chain(db: &Connection, user: i64, urgency: &str) -> Result<Vec<Step>> {
    Ok(db
        .prepare(
            "SELECT id,contact_method_id,delay_minutes FROM user_notification_rules
            WHERE user_id=? AND urgency=? ORDER BY position",
        )?
        .query_map(params![user, urgency], |row| {
            Ok(Step {
                id: row.get(0)?,
                contact_method_id: row.get(1)?,
                delay_minutes: row.get(2)?,
            })
        })?
        .collect::<rusqlite::Result<_>>()?)
}

#[derive(Serialize)]
struct Chains {
    high: Vec<Step>,
    low: Vec<Step>,
}

impl Chains {
    fn of(db: &Connection, user: i64) -> Result<Self> {
        Ok(Self {
            high: chain(db, user, "high")?,
            low: chain(db, user, "low")?,
        })
    }
}

fn chains(State(app): State<Arc<App>>, user: Identity) -> Result<Json<Chains>> {
    Ok(Json(Chains::of(&*app.read()?, user.id)?))
}

#[derive(Deserialize)]
struct NewChains {
    #[serde(default)]
    high: Vec<NewStep>,
    #[serde(default)]
    low: Vec<NewStep>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct NewStep {
    #[serde(default)]
    contact_method_id: i64,
    #[serde(default)]
    delay_minutes: i64,
}

fn check_step(step: &NewStep, methods: &[ContactMethod]) -> Result<()> {
    if !(0..=120).contains(&step.delay_minutes) {
        return Err(validation("Step delays must be between 0 and 120 minutes."));
    }
    let mut methods = methods.iter();
    let Some(method) = methods.find(|method| method.id == step.contact_method_id) else {
        return Err(validation(
            "Every step must reference one of your own contact methods.",
        ));
    };
    if !method.enabled {
        return Err(validation(
            "A step references a disabled contact method. Enable it first.",
        ));
    }
    if !method.verified {
        let number = method.phone().phone_number;
        return Err(validation(&format!(
            "Verify {number} before using it in a rule."
        )));
    }
    Ok(())
}

fn set_chains(
    State(app): State<Arc<App>>,
    user: Identity,
    Body(input): Body<NewChains>,
) -> Result<Json<Chains>> {
    if input.high.len() > MAX_STEPS || input.low.len() > MAX_STEPS {
        return Err(validation("A chain can have at most 10 steps."));
    }
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let methods = ContactMethod::of(&tx, user.id)?;
    for step in input.high.iter().chain(&input.low) {
        check_step(step, &methods)?;
    }
    tx.execute(
        "DELETE FROM user_notification_rules WHERE user_id=?",
        [user.id],
    )?;
    for (urgency, steps) in [("high", &input.high), ("low", &input.low)] {
        for (position, step) in steps.iter().enumerate() {
            tx.execute(
                "INSERT INTO user_notification_rules(user_id,urgency,position,delay_minutes,
                    contact_method_id,created_at) VALUES(?,?,?,?,?,?)",
                params![
                    user.id,
                    urgency,
                    position,
                    step.delay_minutes,
                    step.contact_method_id,
                    now()
                ],
            )?;
        }
    }
    let chains = Chains::of(&tx, user.id)?;
    tx.commit()?;
    Ok(Json(chains))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn method(kind: &str, config: Value) -> ContactMethod {
        ContactMethod {
            id: 1,
            user_id: 1,
            method_type: kind.into(),
            config,
            enabled: true,
            verified: true,
            created_at: String::new(),
        }
    }

    #[test]
    fn the_delivery_log_shows_no_private_address() {
        let target = |kind, config| method(kind, config).target("ann@example.com", "Ann");
        assert_eq!(target("email", json!({})), "ann@example.com (email)");
        assert_eq!(
            target("email", json!({"email": "ann@home.org"})),
            "a***@home.org (email)"
        );
        assert_eq!(
            target("sms", json!({"phoneNumber": "+12025550123"})),
            "***0123 (sms)"
        );
        assert_eq!(target("sms", json!({"phoneNumber": "+12"})), "*** (sms)");
        assert_eq!(target("slack", json!({})), "Ann (slack)");
    }

    #[test]
    fn email_goes_to_the_account_unless_another_address_is_given() {
        let config = |config| method("email", config).delivery_config("ann@example.com");
        assert_eq!(config(json!({}))["recipients"][0], "ann@example.com");
        let own = config(json!({"email": "ann@home.org"}));
        assert_eq!(own["recipients"][0], "ann@home.org");
    }
}
