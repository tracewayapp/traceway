//! A sign-in that was started and not finished, stored so that a Go server (gothic over
//! gorilla/sessions) can finish what this one started and the reverse. The cookie holds the id of a row
//! in oauth_sessions and the row a map from provider to session, each as a gob value that is encrypted
//! with AES-256-CTR and signed.

use std::io::{Read, Write};

use axum::http::HeaderMap;
use base64::{Engine, engine::general_purpose::URL_SAFE};
use chrono::{DateTime, TimeDelta, Utc};
use flate2::{Compression, read::GzDecoder, write::GzEncoder};
use hmac::{Hmac, Mac};
use openssl::{
    rand::rand_bytes,
    symm::{Cipher, decrypt, encrypt},
};
use rusqlite::{OptionalExtension, params, types::Value as Stored};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use url::Url;

use super::provider::Kind;
use crate::controllers::sso::{cookies, setting};
use crate::{
    app::App,
    error::{Result, internal},
    time::{now, stamp},
};

pub const COOKIE: &str = "_gothic_session";
const SECONDS: i64 = 600;
// securecookie's default. The row's own expiry is what ends a sign-in.
const SIGNATURE_SECONDS: i64 = 30 * 86400;

// What gob sends ahead of a map[interface{}]interface{}: its type, under the id 64.
const MAP_TYPE: &[u8] = b"\x0d\x7f\x04\x01\x02\xff\x80\x00\x01\x10\x01\x10\x00\x00";
const MAP_ID: usize = 128;
const STRING_ID: usize = 12;

fn secret(app: &App) -> String {
    match setting("OAUTH_SESSION_SECRET") {
        secret if secret.is_empty() => app.secret.clone(),
        secret => secret,
    }
}

fn block_key(secret: &str) -> [u8; 32] {
    Sha256::digest(format!("{secret}:oauth-session-encryption")).into()
}

fn mac(secret: &str, signed: &[u8]) -> Hmac<Sha256> {
    let mut mac = Hmac::<Sha256>::new_from_slice(secret.as_bytes()).expect("any length is a key");
    mac.update(COOKIE.as_bytes());
    mac.update(b"|");
    mac.update(signed);
    mac
}

fn seal(secret: &str, plain: &[u8], at: i64) -> anyhow::Result<String> {
    let mut sealed = vec![0; 16];
    rand_bytes(&mut sealed)?;
    let hidden = encrypt(
        Cipher::aes_256_ctr(),
        &block_key(secret),
        Some(&sealed),
        plain,
    )?;
    sealed.extend(hidden);
    let mut out = format!("{at}|{}", URL_SAFE.encode(sealed)).into_bytes();
    let sum = mac(secret, &out).finalize().into_bytes();
    out.push(b'|');
    out.extend(sum);
    Ok(URL_SAFE.encode(out))
}

fn unseal(secret: &str, text: &[u8], now: i64) -> Option<Vec<u8>> {
    let raw = URL_SAFE.decode(text).ok()?;
    let mut parts = raw.splitn(3, |b| *b == b'|');
    let (at, sealed, sum) = (parts.next()?, parts.next()?, parts.next()?);
    let signed = &raw[..at.len() + 1 + sealed.len()];
    mac(secret, signed).verify_slice(sum).ok()?;
    let at: i64 = std::str::from_utf8(at).ok()?.parse().ok()?;
    if at < now - SIGNATURE_SECONDS {
        return None;
    }
    let sealed = URL_SAFE.decode(sealed).ok()?;
    let (iv, hidden) = sealed.split_at_checked(16)?;
    decrypt(Cipher::aes_256_ctr(), &block_key(secret), Some(iv), hidden).ok()
}

fn put_number(out: &mut Vec<u8>, n: usize) {
    if n < 128 {
        return out.push(n as u8);
    }
    let bytes = n.to_be_bytes();
    let bytes = &bytes[n.leading_zeros() as usize / 8..];
    out.push((bytes.len() as u8).wrapping_neg());
    out.extend(bytes);
}

fn put_bytes(out: &mut Vec<u8>, bytes: &[u8]) {
    put_number(out, bytes.len());
    out.extend(bytes);
}

fn number(src: &mut &[u8]) -> Option<usize> {
    let (&first, rest) = src.split_first()?;
    *src = rest;
    if first < 128 {
        return Some(first.into());
    }
    let (bytes, rest) = src.split_at_checked(first.wrapping_neg().into())?;
    *src = rest;
    bytes
        .iter()
        .try_fold(0usize, |n, b| Some(n.checked_mul(256)? | usize::from(*b)))
}

fn bytes<'a>(src: &mut &'a [u8]) -> Option<&'a [u8]> {
    let n = number(src)?;
    let (bytes, rest) = src.split_at_checked(n)?;
    *src = rest;
    Some(bytes)
}

fn expect(src: &mut &[u8], n: usize) -> Option<()> {
    (number(src)? == n).then_some(())
}

fn encode_id(id: &str) -> Vec<u8> {
    let mut value = vec![STRING_ID as u8, 0];
    put_bytes(&mut value, id.as_bytes());
    let mut out = vec![];
    put_bytes(&mut out, &value);
    out
}

fn decode_id(mut src: &[u8]) -> Option<String> {
    let mut value = bytes(&mut src)?;
    expect(&mut value, STRING_ID)?;
    expect(&mut value, 0)?;
    String::from_utf8(bytes(&mut value)?.to_vec()).ok()
}

fn encode_sessions(provider: &str, session: &[u8]) -> Vec<u8> {
    let mut map = vec![];
    put_number(&mut map, MAP_ID);
    map.extend([0, 1]);
    for text in [provider.as_bytes(), session] {
        put_bytes(&mut map, b"string");
        put_number(&mut map, STRING_ID);
        let mut value = vec![0];
        put_bytes(&mut value, text);
        put_bytes(&mut map, &value);
    }
    let mut out = MAP_TYPE.to_vec();
    put_bytes(&mut out, &map);
    out
}

fn decode_session(mut src: &[u8], provider: &str) -> Option<Vec<u8>> {
    let mut map = loop {
        let mut message = bytes(&mut src)?;
        // A negative id, which gob writes as an odd number, defines a type.
        if number(&mut message)? % 2 == 0 {
            break message;
        }
    };
    expect(&mut map, 0)?;
    let text = |map: &mut &[u8]| {
        (bytes(map)? == b"string").then_some(())?;
        expect(map, STRING_ID)?;
        let mut value = bytes(map)?;
        expect(&mut value, 0)?;
        Some(bytes(&mut value)?.to_vec())
    };
    for _ in 0..number(&mut map)? {
        let (key, value) = (text(&mut map)?, text(&mut map)?);
        if key == provider.as_bytes() {
            return Some(value);
        }
    }
    None
}

fn goth_name(kind: Kind) -> &'static str {
    match kind {
        Kind::Oidc => "openid-connect",
        kind => kind.name(),
    }
}

fn cookie(base: &str, value: &str, expires: DateTime<Utc>, max_age: i64) -> String {
    let secure = if base.starts_with("https://") {
        "; Secure"
    } else {
        ""
    };
    let expires = expires.format("%a, %d %b %Y %H:%M:%S GMT");
    format!(
        "{COOKIE}={value}; Path=/; Expires={expires}; Max-Age={max_age}; HttpOnly{secure}; SameSite=Lax"
    )
}

pub fn cleared(base: &str) -> String {
    cookie(base, "", DateTime::UNIX_EPOCH, 0)
}

/// Remembers the address the browser is sent to, which carries the state, and returns the cookie.
pub fn start(app: &App, base: &str, kind: Kind, url: &Url) -> Result<String> {
    let mut id = [0; 32];
    rand_bytes(&mut id).map_err(internal)?;
    let id = hex::encode(id);
    let mut zip = GzEncoder::new(vec![], Compression::default());
    zip.write_all(json!({"AuthURL": url.as_str()}).to_string().as_bytes())
        .map_err(internal)?;
    let session = encode_sessions(goth_name(kind), &zip.finish().map_err(internal)?);
    let secret = secret(app);
    let at = Utc::now();
    let expires = at + TimeDelta::seconds(SECONDS);
    let data = seal(&secret, &session, at.timestamp()).map_err(internal)?;
    let db = app.db()?;
    db.execute("DELETE FROM oauth_sessions WHERE expires_at<=?", [now()])?;
    db.execute(
        "INSERT INTO oauth_sessions(id,data,expires_at) VALUES(?,?,?)",
        params![id, data.as_bytes(), stamp(expires)],
    )?;
    let value = seal(&secret, &encode_id(&id), at.timestamp()).map_err(internal)?;
    Ok(cookie(base, &value, expires, SECONDS))
}

/// What a browser that comes back from a provider had started.
pub enum Pending {
    /// Nothing, or too long ago.
    Missing,
    /// A sign-in with another provider or another state.
    Foreign,
    Started,
}

/// Uses up the browser's sign-in, whatever its outcome.
pub fn take(app: &App, headers: &HeaderMap, kind: Kind, state: &str) -> Result<Pending> {
    let secret = secret(app);
    let at = Utc::now().timestamp();
    let id = cookies(headers)
        .find(|(name, _)| *name == COOKIE)
        .and_then(|(_, value)| unseal(&secret, value.as_bytes(), at))
        .and_then(|plain| decode_id(&plain));
    let Some(id) = id else {
        return Ok(Pending::Missing);
    };
    let stored = app
        .db()?
        .query_row(
            "DELETE FROM oauth_sessions WHERE id=? AND expires_at>? RETURNING data",
            params![id, now()],
            |row| row.get(0),
        )
        .optional()?;
    let data = match stored {
        None => return Ok(Pending::Missing),
        Some(Stored::Blob(data)) => data,
        // PostgreSQL's text form of BYTEA.
        Some(Stored::Text(text)) => {
            hex::decode(text.trim_start_matches("\\x")).map_err(internal)?
        }
        Some(_) => vec![],
    };
    let started = unseal(&secret, &data, at)
        .and_then(|sessions| decode_session(&sessions, goth_name(kind)))
        .and_then(|session| state_of(&session));
    Ok(match started {
        Some(started) if !state.is_empty() && started == state => Pending::Started,
        _ => Pending::Foreign,
    })
}

/// The state in the address of a stored session.
fn state_of(session: &[u8]) -> Option<String> {
    let mut text = String::new();
    GzDecoder::new(session)
        .take(1 << 20)
        .read_to_string(&mut text)
        .ok()?;
    let session: Value = serde_json::from_str(&text).ok()?;
    let url = Url::parse(session["AuthURL"].as_str()?).ok()?;
    let (_, state) = url.query_pairs().find(|(key, _)| key == "state")?;
    Some(state.into_owned())
}

#[cfg(test)]
mod tests {
    use super::*;

    // gob.NewEncoder(&b).Encode(...) of the values Go's store writes.
    const GO_ID: &[u8] = b"\x05\x0c\x00\x02ID";
    const GO_MAP: &[u8] = b"\x0d\x7f\x04\x01\x02\xff\x80\x00\x01\x10\x01\x10\x00\x00\x2d\xff\x80\x00\x01\x06string\x0c\x10\x00\x0eopenid-connect\x06string\x0c\x07\x00\x05value";

    #[test]
    fn gob_is_what_go_writes() {
        assert_eq!(encode_id("ID"), GO_ID);
        assert_eq!(decode_id(GO_ID).as_deref(), Some("ID"));
        assert_eq!(encode_sessions("openid-connect", b"value"), GO_MAP);
        assert_eq!(
            decode_session(GO_MAP, "openid-connect").as_deref(),
            Some(&b"value"[..])
        );
        assert_eq!(decode_session(GO_MAP, "github"), None);
        for length in [0, 127, 128, 300, 70_000] {
            let session = vec![b'v'; length];
            let map = encode_sessions("google", &session);
            assert_eq!(decode_session(&map, "google"), Some(session));
        }
        for end in 0..GO_MAP.len() {
            assert_eq!(decode_session(&GO_MAP[..end], "openid-connect"), None);
        }
    }

    #[test]
    fn only_the_signed_value_opens() {
        let sealed = seal("secret", b"plain", 1000).unwrap();
        let open = |text: &str, now| unseal("secret", text.as_bytes(), now);
        assert_eq!(open(&sealed, 1000).as_deref(), Some(&b"plain"[..]));
        assert_eq!(open(&sealed, 1001 + SIGNATURE_SECONDS), None);
        assert_eq!(unseal("other", sealed.as_bytes(), 1000), None);
        let raw = URL_SAFE.decode(&sealed).unwrap();
        for i in 0..raw.len() {
            let mut raw = raw.clone();
            raw[i] ^= 1;
            assert_eq!(open(&URL_SAFE.encode(raw), 1000), None, "byte {i}");
        }
    }
}
