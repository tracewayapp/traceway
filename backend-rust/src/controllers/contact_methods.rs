//! How a person wants to be paged: their contact methods, and the order in which those are tried.

use std::{sync::Arc, time::Duration};

use axum::{
    Json, Router,
    extract::{Path, State},
    http::StatusCode,
    routing::{get, post, put},
};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

use crate::{
    Connection,
    app::App,
    error::{Result, err, validation},
    json::{object, same},
    middleware::{
        auth::Identity,
        endpoint::{Role, allow},
        extract::Body,
    },
    models::contact_method::{ChainStep, ContactMethod},
    notifications::{
        OUTBOX,
        adapters::{
            Adapter,
            sms::{self, Sms},
        },
        delivery::{self, Purpose},
    },
    oncall::{
        contact::Email,
        verification::{self, Outcome},
    },
    repositories::transactional::{
        user_contact_methods::{self, Settings},
        user_notification_rules, users,
    },
    services::mail,
    synthetics::network,
    time::now,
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

fn find(db: &Connection, user: i64, id: i64) -> Result<ContactMethod> {
    user_contact_methods::find(db, user, id)?.ok_or_else(|| err(404, "Contact method not found"))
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
    let methods = user_contact_methods::list(&*app.read()?, user.id)?;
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
    users::lock(&tx, user.id)?;
    let known = user_contact_methods::list(&tx, user.id)?;
    let same = |method: &ContactMethod| method.method_type == kind && same(&method.config, &config);
    if known.iter().any(same) {
        return Err(validation("You already have this contact method."));
    }
    let settings = Settings {
        kind,
        config: &config,
        enabled: input.enabled.unwrap_or(true),
    };
    let id = user_contact_methods::insert(&tx, user.id, &settings, &now())?;
    if kind == "sms" {
        let phone = object(&config).unwrap_or_default();
        verification::begin(&app, &tx, id, &phone)?;
    }
    let method = find(&tx, user.id, id)?;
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
    let old = find(&*app.read()?, user.id, id)?;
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
    users::lock(&tx, user.id)?;
    let old = find(&tx, user.id, id)?;
    let phone: Sms = object(config).unwrap_or_default();
    let new_number = kind == "sms" && (changed || phone.phone_number != old.phone().phone_number);
    if new_number && !sms::enabled() {
        return Err(validation(sms::UNAVAILABLE));
    }
    let verified = kind != "sms" || (!new_number && old.verified);
    let settings = Settings {
        kind,
        config,
        enabled: input.enabled.unwrap_or(old.enabled),
    };
    user_contact_methods::update(&tx, id, &settings, verified)?;
    if old.is_sms() && kind != "sms" {
        delivery::cancel(&tx, Purpose::Verification { method: id })?;
    }
    if new_number {
        verification::begin(&app, &tx, id, &phone)?;
    }
    let method = find(&tx, user.id, id)?;
    tx.commit()?;
    OUTBOX.notify();
    Ok(Json(method))
}

fn delete(State(app): State<Arc<App>>, user: Identity, Path(id): Path<i64>) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    users::lock(&tx, user.id)?;
    find(&tx, user.id, id)?;
    delivery::cancel(&tx, Purpose::Verification { method: id })?;
    user_contact_methods::delete(&tx, id)?;
    tx.commit()?;
    Ok(Json(json!({"message": "Contact method deleted"})))
}

fn test(State(app): State<Arc<App>>, user: Identity, Path(id): Path<i64>) -> Result<Json<Value>> {
    let method = find(&*app.read()?, user.id, id)?;
    if method.is_sms() && !sms::enabled() {
        return Err(validation(sms::UNAVAILABLE));
    }
    if !method.verified {
        return Err(validation("Verify this phone number before testing it."));
    }
    delivery::test_contact_method(&method.method_type, &method.delivery_config(&user.email))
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
    users::lock(&tx, user.id)?;
    find(&tx, user.id, id)?;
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
    users::lock(&tx, user.id)?;
    let method = find(&tx, user.id, id)?;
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

#[derive(Serialize)]
struct Chains {
    high: Vec<ChainStep>,
    low: Vec<ChainStep>,
}

impl Chains {
    fn of(db: &Connection, user: i64) -> Result<Self> {
        Ok(Self {
            high: user_notification_rules::chain(db, user, "high")?,
            low: user_notification_rules::chain(db, user, "low")?,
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
    users::lock(&tx, user.id)?;
    let methods = user_contact_methods::list(&tx, user.id)?;
    for step in input.high.iter().chain(&input.low) {
        check_step(step, &methods)?;
    }
    user_notification_rules::clear(&tx, user.id)?;
    for (urgency, steps) in [("high", &input.high), ("low", &input.low)] {
        for (position, step) in steps.iter().enumerate() {
            let step = user_notification_rules::NewStep {
                urgency,
                position,
                delay_minutes: step.delay_minutes,
                contact_method: step.contact_method_id,
            };
            user_notification_rules::insert(&tx, user.id, &step, &now())?;
        }
    }
    let chains = Chains::of(&tx, user.id)?;
    tx.commit()?;
    Ok(Json(chains))
}
