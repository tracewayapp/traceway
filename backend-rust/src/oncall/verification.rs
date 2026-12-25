//! Proving that a phone number belongs to whoever entered it: a code sent to it, typed back in.

use std::time::Duration;

use chrono::{TimeDelta, Utc};
use rusqlite::params;
use subtle::ConstantTimeEq;

use crate::{
    Connection,
    app::App,
    error::{Result, err, internal, validation},
    middleware::auth,
    models::message::{Message, Severity},
    notifications::{
        adapters::sms::{self, Sms},
        delivery::{self, Purpose},
    },
    time::{now, stamp},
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
    let number = auth::hash(&phone.phone_number);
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
    db.execute(
        "UPDATE user_contact_methods SET verified=false,verification_code_hash=?,verification_attempts=0,
        verification_expires_at=? WHERE id=?",
        params![auth::hash(&code), stamp(Utc::now() + LIFETIME), method],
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
    let (verified, valid, attempts, hash): (bool, bool, i64, String) = db.query_row(
        "SELECT verified,coalesce(verification_expires_at>=?,false),verification_attempts,
        verification_code_hash FROM user_contact_methods WHERE id=?",
        params![now(), method],
        |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?, row.get(3)?)),
    )?;
    if verified {
        return Ok(Outcome::Verified);
    }
    if !valid {
        return Ok(Outcome::Refused("The code has expired. Request a new one."));
    }
    let counted = attempts < MAX_ATTEMPTS
        && db.execute(
            "UPDATE user_contact_methods SET verification_attempts=verification_attempts+1
            WHERE id=? AND verification_code_hash=? AND verification_attempts<?",
            params![method, hash, MAX_ATTEMPTS],
        )? == 1;
    if !counted {
        return Ok(Outcome::Refused("Too many attempts. Request a new code."));
    }
    if !bool::from(auth::hash(code).as_bytes().ct_eq(hash.as_bytes())) {
        return Ok(Outcome::Refused("The code is not correct."));
    }
    db.execute(
        "UPDATE user_contact_methods SET verified=true,verification_code_hash='',
        verification_expires_at=NULL,verification_attempts=0 WHERE id=?",
        [method],
    )?;
    delivery::cancel(db, Purpose::Verification { method })?;
    Ok(Outcome::Verified)
}
