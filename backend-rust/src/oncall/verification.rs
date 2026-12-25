//! Proving that a phone number belongs to whoever entered it: a code sent to it, typed back in.

use std::time::Duration;

use chrono::{TimeDelta, Utc};
use subtle::ConstantTimeEq;

use crate::{
    Connection,
    app::App,
    error::{Result, err, internal, validation},
    models::message::{Message, Severity},
    notifications::{
        adapters::sms::{self, Sms},
        delivery::{self, Purpose},
    },
    repositories::transactional::user_contact_methods,
    services::credentials,
    time::stamp,
};

const LIFETIME: TimeDelta = TimeDelta::minutes(10);
const MAX_ATTEMPTS: i64 = 5;
const HOUR: Duration = Duration::from_secs(3600);
const MAX_CODES_PER_HOUR: u32 = 3;

/// Sends a new code, which replaces an earlier one.
pub fn begin(app: &App, db: &Connection, method: i64, phone: &Sms) -> Result<()> {
    if !sms::enabled() {
        return Err(validation(sms::UNAVAILABLE));
    }
    phone.validate().map_err(|problem| validation(&problem))?;
    let number = credentials::hash(&phone.phone_number);
    app.limits
        .check(format!("sms:{number}"), MAX_CODES_PER_HOUR, HOUR)
        .map_err(|_| {
            err(
                429,
                "Too many verification codes were sent to this number recently. Try again in an hour.",
            )
        })?;
    let code = code()?;
    delivery::cancel(db, Purpose::Verification { method })?;
    user_contact_methods::set_code(
        db,
        method,
        &credentials::hash(&code),
        &stamp(Utc::now() + LIFETIME),
    )?;
    let message = Message {
        subject: format!("Your Traceway verification code is {code}"),
        severity: Severity::Info,
        ..Message::default()
    };
    delivery::enqueue(
        db,
        Purpose::Verification { method },
        ("sms", &serde_json::to_string(phone).map_err(internal)?),
        &message,
        Utc::now(),
    )?;
    Ok(())
}

/// Six digits, each number as likely as any other.
fn code() -> Result<String> {
    const CODES: u32 = 1_000_000;
    loop {
        let mut bytes = [0; 4];
        openssl::rand::rand_bytes(&mut bytes).map_err(internal)?;
        let number = u32::from_ne_bytes(bytes);
        if number < u32::MAX / CODES * CODES {
            return Ok(format!("{:06}", number % CODES));
        }
    }
}

pub enum Outcome {
    Verified,
    /// Why not. The attempt counts, so the transaction has to be committed all the same.
    Refused(&'static str),
}

pub fn check(db: &Connection, method: i64, code: &str) -> Result<Outcome> {
    let sent = user_contact_methods::verification(db, method)?;
    if sent.verified {
        return Ok(Outcome::Verified);
    }
    if !sent.valid {
        return Ok(Outcome::Refused("The code has expired. Request a new one."));
    }
    let counted = sent.attempts < MAX_ATTEMPTS
        && user_contact_methods::count_attempt(db, method, &sent.code_hash, MAX_ATTEMPTS)?;
    if !counted {
        return Ok(Outcome::Refused("Too many attempts. Request a new code."));
    }
    if !bool::from(
        credentials::hash(code)
            .as_bytes()
            .ct_eq(sent.code_hash.as_bytes()),
    ) {
        return Ok(Outcome::Refused("The code is not correct."));
    }
    user_contact_methods::set_verified(db, method)?;
    delivery::cancel(db, Purpose::Verification { method })?;
    Ok(Outcome::Verified)
}
