//! The providers people can sign in through, and what each tells about them.

use std::time::Duration;

use anyhow::{Context, ensure};
use jsonwebtoken::{Algorithm, DecodingKey, Header, Validation, decode, decode_header, jwk::Jwk};
use reqwest::blocking::Client;
use serde::Deserialize;
use serde_json::{Map, Value};
use url::Url;

use super::setting;
use crate::{egress, models::organization::OrgRole, monitoring};

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Kind {
    Google,
    Github,
    Oidc,
}

impl Kind {
    pub fn name(self) -> &'static str {
        match self {
            Self::Google => "google",
            Self::Github => "github",
            Self::Oidc => "oidc",
        }
    }

    /// Whether the provider says that the address in `claims` is the user's own.
    fn vouches_for_email(self, claims: &Value) -> bool {
        let is_true = |claim: &str| match &claims[claim] {
            Value::Bool(verified) => *verified,
            Value::String(verified) => verified.eq_ignore_ascii_case("true"),
            _ => false,
        };
        match self {
            // It gives out verified addresses only.
            Self::Github => true,
            Self::Google => is_true("verified_email") || is_true("email_verified"),
            Self::Oidc => is_true("email_verified"),
        }
    }
}

pub struct Provider {
    pub kind: Kind,
    client_id: String,
    client_secret: String,
    scope: String,
    endpoints: Endpoints,
}

struct Endpoints {
    authorization: Url,
    token: String,
    /// Empty when the ID token says it all.
    user_info: String,
    /// Empty except for OIDC.
    issuer: String,
    /// Where the keys of ID tokens are, when the provider was discovered.
    keys: String,
}

/// An OIDC provider's own description of itself.
#[derive(Default, Deserialize)]
#[serde(default)]
struct Discovered {
    authorization_endpoint: String,
    token_endpoint: String,
    userinfo_endpoint: String,
    issuer: String,
    jwks_uri: String,
}

/// The providers this instance has credentials for.
pub fn providers() -> Vec<Provider> {
    [Kind::Google, Kind::Github, Kind::Oidc]
        .into_iter()
        .filter_map(|kind| {
            let prefix = kind.name().to_uppercase();
            let client_id = setting(&format!("{prefix}_CLIENT_ID"));
            let client_secret = setting(&format!("{prefix}_CLIENT_SECRET"));
            if client_id.is_empty() || client_secret.is_empty() {
                return None;
            }
            Some(Provider {
                kind,
                client_id,
                client_secret,
                scope: scope(kind),
                endpoints: Endpoints::of(kind)?,
            })
        })
        .collect()
}

fn scope(kind: Kind) -> String {
    match kind {
        Kind::Google => "email profile".into(),
        Kind::Github => "user:email".into(),
        Kind::Oidc => {
            let extra = setting("OIDC_EXTRA_SCOPES");
            let extra = extra.split(',').map(str::trim);
            ["openid", "email", "profile"]
                .into_iter()
                .chain(extra.filter(|scope| !scope.is_empty()))
                .collect::<Vec<_>>()
                .join(" ")
        }
    }
}

impl Endpoints {
    fn of(kind: Kind) -> Option<Self> {
        match kind {
            Kind::Google => Self::fixed(
                "https://accounts.google.com/o/oauth2/auth",
                "https://oauth2.googleapis.com/token",
                "https://www.googleapis.com/oauth2/v2/userinfo",
            ),
            Kind::Github => Self::fixed(
                "https://github.com/login/oauth/authorize",
                "https://github.com/login/oauth/access_token",
                "https://api.github.com/user",
            ),
            Kind::Oidc => match setting("OIDC_DISCOVERY_URL") {
                url if url.is_empty() => Self::configured(),
                url => match discover(&url) {
                    Ok(discovered) => Self::discovered(discovered),
                    Err(_) => {
                        monitoring::capture(
                            "OIDC provider init failed (discovery URL may be unreachable)",
                        );
                        None
                    }
                },
            },
        }
    }

    fn fixed(authorization: &str, token: &str, user_info: &str) -> Option<Self> {
        Some(Self {
            authorization: Url::parse(authorization).ok()?,
            token: token.into(),
            user_info: user_info.into(),
            issuer: String::new(),
            keys: String::new(),
        })
    }

    fn configured() -> Option<Self> {
        let authorization = Url::parse(&setting("OIDC_AUTH_URL")).ok()?;
        let token = setting("OIDC_TOKEN_URL");
        (!token.is_empty()).then(|| Self {
            issuer: authorization.origin().ascii_serialization(),
            authorization,
            token,
            user_info: setting("OIDC_USER_INFO_URL"),
            keys: String::new(),
        })
    }

    fn discovered(provider: Discovered) -> Option<Self> {
        let authorization = Url::parse(&provider.authorization_endpoint).ok()?;
        let complete = !provider.token_endpoint.is_empty() && !provider.issuer.is_empty();
        complete.then_some(Self {
            authorization,
            token: provider.token_endpoint,
            user_info: provider.userinfo_endpoint,
            issuer: provider.issuer,
            keys: provider.jwks_uri,
        })
    }
}

fn client() -> anyhow::Result<Client> {
    Ok(egress::builder().timeout(Duration::from_secs(10)).build()?)
}

fn discover(url: &str) -> anyhow::Result<Discovered> {
    Ok(client()?.get(url).send()?.error_for_status()?.json()?)
}

#[derive(Default, Deserialize)]
#[serde(default)]
struct Tokens {
    access_token: String,
    id_token: String,
}

/// Who signed in, as their provider describes them.
pub struct Profile {
    pub subject: String,
    /// Empty when the provider does not tell.
    pub email: String,
    pub email_verified: bool,
    pub name: String,
    pub avatar: String,
    claims: Value,
}

impl Profile {
    fn new(kind: Kind, claims: Value) -> anyhow::Result<Self> {
        let text = |claim: &str| claims[claim].as_str().unwrap_or_default().to_owned();
        let (subject, avatar) = match kind {
            Kind::Google => ("id", "picture"),
            Kind::Github => ("id", "avatar_url"),
            Kind::Oidc => ("sub", "picture"),
        };
        let subject = match &claims[subject] {
            Value::String(id) if !id.is_empty() => id.clone(),
            Value::Number(id) => id.to_string(),
            _ => anyhow::bail!("the provider does not identify the user"),
        };
        let email = text("email");
        let name = ["name", "nickname", "login"]
            .into_iter()
            .map(text)
            .find(|name| !name.is_empty());
        Ok(Self {
            subject,
            email_verified: kind.vouches_for_email(&claims),
            name: name.unwrap_or_else(|| email.clone()),
            email,
            avatar: text(avatar),
            claims,
        })
    }

    /// The role the operator gave to one of the user's groups. The highest counts.
    pub fn role(&self) -> Option<&'static str> {
        let roles = serde_json::from_str(&setting("OIDC_ROLE_MAP")).ok()?;
        role_in(&self.claims, &setting("OIDC_ROLE_CLAIM"), &roles)
    }

    /// The name of the organization the user belongs to, or an empty string.
    pub fn organization(&self) -> &str {
        self.claims[setting("OIDC_ORG_CLAIM")]
            .as_str()
            .unwrap_or_default()
    }
}

fn role_in(claims: &Value, path: &str, roles: &Value) -> Option<&'static str> {
    let claim = path.split('.').fold(claims, |claim, key| &claim[key]);
    let groups = match claim {
        Value::Array(groups) => groups.as_slice(),
        group => std::slice::from_ref(group),
    };
    [OrgRole::Admin, OrgRole::User, OrgRole::Readonly]
        .into_iter()
        .map(OrgRole::as_str)
        .find(|role| {
            groups
                .iter()
                .filter_map(Value::as_str)
                .any(|group| roles[group] == *role)
        })
}

impl Provider {
    fn callback_url(&self, base: &str) -> String {
        format!("{base}/api/auth/callback/{}", self.kind.name())
    }

    /// Where the browser goes to sign in.
    pub fn sign_in_url(&self, base: &str, state: &str) -> Url {
        let mut url = self.endpoints.authorization.clone();
        url.query_pairs_mut()
            .append_pair("client_id", &self.client_id)
            .append_pair("redirect_uri", &self.callback_url(base))
            .append_pair("response_type", "code")
            .append_pair("scope", &self.scope)
            .append_pair("state", state);
        url
    }

    /// Who the code that the browser came back with stands for.
    pub fn profile(&self, base: &str, code: &str) -> anyhow::Result<Profile> {
        let http = client()?;
        let tokens = self.exchange(&http, base, code)?;
        let get = |url: &str| -> anyhow::Result<Value> {
            let request = http.get(url).bearer_auth(&tokens.access_token);
            Ok(request.send()?.error_for_status()?.json()?)
        };
        let mut claims = if self.kind == Kind::Oidc {
            self.verified_claims(&http, &tokens.id_token)?
        } else {
            Map::new()
        };
        if !self.endpoints.user_info.is_empty() {
            let info: Map<String, Value> = serde_json::from_value(get(&self.endpoints.user_info)?)?;
            ensure!(
                self.kind != Kind::Oidc || info.get("sub") == claims.get("sub"),
                "the user info is about somebody else"
            );
            claims.extend(info);
        }
        let hidden = claims
            .get("email")
            .and_then(Value::as_str)
            .is_none_or(str::is_empty);
        if self.kind == Kind::Github && hidden {
            let emails: Vec<GithubEmail> =
                serde_json::from_value(get("https://api.github.com/user/emails")?)?;
            if let Some(own) = emails
                .into_iter()
                .find(|email| email.primary && email.verified)
            {
                claims.insert("email".into(), own.email.into());
            }
        }
        Profile::new(self.kind, Value::Object(claims))
    }

    fn exchange(&self, http: &Client, base: &str, code: &str) -> anyhow::Result<Tokens> {
        let callback = self.callback_url(base);
        let grant = [
            ("grant_type", "authorization_code"),
            ("code", code),
            ("redirect_uri", &callback),
        ];
        let request = || {
            http.post(&self.endpoints.token)
                .header("Accept", "application/json")
        };
        let mut response = request()
            .basic_auth(&self.client_id, Some(&self.client_secret))
            .form(&grant)
            .send()?;
        // Some providers read the credentials of a client from the body only.
        if matches!(response.status().as_u16(), 400 | 401) {
            let credentials = [
                ("client_id", self.client_id.as_str()),
                ("client_secret", self.client_secret.as_str()),
            ];
            let form = [grant.as_slice(), credentials.as_slice()].concat();
            response = request().form(&form).send()?;
        }
        let tokens: Tokens = response.error_for_status()?.json()?;
        ensure!(!tokens.access_token.is_empty(), "missing access token");
        Ok(tokens)
    }

    fn verified_claims(&self, http: &Client, token: &str) -> anyhow::Result<Map<String, Value>> {
        let header = decode_header(token)?;
        let mut validation = Validation::new(header.alg);
        validation.set_issuer(&[&self.endpoints.issuer]);
        validation.set_audience(&[&self.client_id]);
        validation.set_required_spec_claims(&["iss", "aud", "exp", "sub"]);
        let key = match header.alg {
            Algorithm::HS256 | Algorithm::HS384 | Algorithm::HS512 => {
                DecodingKey::from_secret(self.client_secret.as_bytes())
            }
            // Endpoints configured by hand name no key set. The token came straight from the token
            // endpoint, which OpenID Connect Core 3.1.3.7 lets stand in for the signature.
            _ if self.endpoints.keys.is_empty() => {
                validation.insecure_disable_signature_validation();
                DecodingKey::from_secret(&[])
            }
            _ => {
                let keys: Keys = http
                    .get(&self.endpoints.keys)
                    .send()?
                    .error_for_status()?
                    .json()?;
                keys.of(&header).context("unknown signing key")?
            }
        };
        Ok(decode(token, &key, &validation)?.claims)
    }
}

/// What a provider signs with. It may publish keys of kinds this server cannot read next to it.
#[derive(Deserialize)]
struct Keys {
    keys: Vec<Value>,
}

impl Keys {
    /// The key a token names. One that names none is signed with the only key there is for its
    /// algorithm.
    fn of(self, header: &Header) -> Option<DecodingKey> {
        let family = match header.alg {
            Algorithm::ES256 | Algorithm::ES384 => "EC",
            Algorithm::EdDSA => "OKP",
            _ => "RSA",
        };
        let signs = |key: &Value| match &header.kid {
            Some(id) => key["kid"] == *id,
            None => key["kty"] == family && key["use"] != "enc",
        };
        let mut keys = self.keys.into_iter().filter(signs).filter_map(|key| {
            let key: Jwk = serde_json::from_value(key).ok()?;
            DecodingKey::from_jwk(&key).ok()
        });
        let key = keys.next();
        key.filter(|_| header.kid.is_some() || keys.next().is_none())
    }
}

#[derive(Deserialize)]
struct GithubEmail {
    email: String,
    primary: bool,
    verified: bool,
}

#[cfg(test)]
mod tests {
    use serde_json::json;

    use super::*;

    #[test]
    fn a_provider_vouches_for_an_email_in_its_own_claim() {
        let vouches = |kind: Kind, claims| kind.vouches_for_email(&claims);
        assert!(vouches(Kind::Github, json!({})));
        assert!(vouches(Kind::Google, json!({"verified_email": true})));
        assert!(vouches(Kind::Google, json!({"email_verified": "TRUE"})));
        assert!(vouches(Kind::Google, json!({"email_verified": true})));
        assert!(!vouches(Kind::Google, json!({"email_verified": "yes"})));
        assert!(vouches(Kind::Oidc, json!({"email_verified": "True"})));
        assert!(!vouches(Kind::Oidc, json!({"verified_email": true})));
        assert!(!vouches(Kind::Oidc, json!({})));
    }

    #[test]
    fn the_highest_role_of_the_groups_counts() {
        let claims = json!({"realm": {"groups": ["dev", "ops", 5]}, "group": "dev"});
        let roles = json!({"dev": "readonly", "ops": "admin", "boss": "owner"});
        assert_eq!(role_in(&claims, "realm.groups", &roles), Some("admin"));
        assert_eq!(role_in(&claims, "group", &roles), Some("readonly"));
        assert_eq!(role_in(&claims, "missing", &roles), None);
        assert_eq!(role_in(&json!({"group": "boss"}), "group", &roles), None);
    }

    #[test]
    fn a_profile_has_a_subject_and_a_name() {
        let profile = Profile::new(
            Kind::Github,
            json!({"id": 7, "login": "jo", "name": "", "email": "jo@x.com", "avatar_url": "a"}),
        )
        .unwrap();
        assert_eq!(
            (&*profile.subject, &*profile.name, &*profile.avatar),
            ("7", "jo", "a")
        );
        assert!(Profile::new(Kind::Oidc, json!({"id": "7"})).is_err());
        let unnamed = Profile::new(Kind::Oidc, json!({"sub": "7", "email": "jo@x.com"})).unwrap();
        assert_eq!(unnamed.name, "jo@x.com");
    }
}
