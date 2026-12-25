//! What a monitor does: an HTTP request, a TCP connection or a browser script.

mod host;
mod http;
mod redirect;
mod tcp;
mod tunnel;

use std::{collections::BTreeMap, time::Duration};

use chrono::Utc;
use openssl::{asn1::Asn1Time, x509::X509};
use serde::{Deserialize, Serialize, de::DeserializeOwned};
use serde_json::Value;

pub use http::Http;
pub use tcp::Tcp;

use crate::{
    error::{Result, validation},
    json::object,
};

const MAX_SCRIPT: usize = 100 << 10;

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "lowercase")]
pub enum Kind {
    Http,
    Tcp,
    Browser,
}

impl Kind {
    pub fn parse(name: &str) -> Option<Self> {
        [Self::Http, Self::Tcp, Self::Browser]
            .into_iter()
            .find(|kind| kind.as_str() == name)
    }

    pub fn as_str(self) -> &'static str {
        match self {
            Self::Http => "http",
            Self::Tcp => "tcp",
            Self::Browser => "browser",
        }
    }
}

#[derive(PartialEq)]
pub enum Probe {
    Http(Box<Http>),
    Tcp(Tcp),
    Browser(Browser),
}

#[derive(Default, Deserialize, PartialEq)]
#[serde(default)]
pub struct Browser {
    script: String,
    env: BTreeMap<String, String>,
}

fn settings<T: DeserializeOwned>(config: &Value) -> Result<T> {
    object(config).map_err(|_| validation("The check configuration is not valid JSON."))
}

impl Probe {
    pub fn read(kind: Kind, config: &Value) -> Result<Self> {
        Ok(match kind {
            Kind::Http => Self::Http(settings(config)?),
            Kind::Tcp => Self::Tcp(settings(config)?),
            Kind::Browser => Self::Browser(settings(config)?),
        })
    }

    /// Looks up the host when only public ones are allowed, which must not happen in a transaction.
    pub fn validate(&self) -> Result<()> {
        match self {
            Self::Http(http) => http.validate(),
            Self::Tcp(tcp) => tcp.validate(),
            Self::Browser(Browser { script, .. }) if script.trim().is_empty() => {
                Err(validation("A Playwright test script is required."))
            }
            Self::Browser(Browser { script, .. }) if script.len() > MAX_SCRIPT => {
                Err(validation("The test script must be 100KB or smaller."))
            }
            Self::Browser(_) => Ok(()),
        }
    }

    /// Whether sending the probe a second time does no harm.
    pub fn repeatable(&self) -> bool {
        match self {
            Self::Http(http) => http.repeatable(),
            Self::Tcp(_) => true,
            Self::Browser(_) => false,
        }
    }

    pub fn run(&self, timeout: Duration) -> Measurement {
        let mut measured = Measurement::default();
        let result = match self {
            Self::Http(http) => http.run(timeout, &mut measured),
            Self::Tcp(tcp) => tcp.run(timeout, &mut measured),
            Self::Browser(_) => Err("browser checks need a runner".into()),
        };
        measured.error = result.err();
        measured
    }
}

/// What a probe found, as far as it got.
#[derive(Default)]
pub struct Measurement {
    pub latency_ms: f64,
    /// 0 without an HTTP answer.
    pub status_code: u16,
    /// Until the certificate expires, if there was one.
    pub tls_days: Option<i64>,
    /// What was wrong, if anything.
    pub error: Option<String>,
}

impl Measurement {
    /// Adds the certificate the probe saw.
    fn certificate(&mut self, certificate: &X509) {
        // Certificates use whole seconds, and one that expires within a day has 0 days left.
        let left = Asn1Time::from_unix(Utc::now().timestamp() + 1)
            .and_then(|now| now.diff(certificate.not_after()));
        self.tls_days = left.ok().map(|left| i64::from(left.days.max(0)));
    }

    /// Says what is wrong with the certificate, if it has to be valid for `minimum` more days.
    fn expiry(&self, minimum: i64, no_tls: &str) -> Option<String> {
        if minimum <= 0 {
            return None;
        }
        match self.tls_days {
            None => Some(format!("TLS expiry assertion set but {no_tls}")),
            Some(days) if days < minimum => Some(format!(
                "TLS certificate expires in {days} days (minimum {minimum})"
            )),
            Some(_) => None,
        }
    }
}
