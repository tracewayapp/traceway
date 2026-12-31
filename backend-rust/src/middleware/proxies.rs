//! The address of a client behind reverse proxies.

use std::{env, net::IpAddr, sync::Once};

use anyhow::Context;
use axum::http::{HeaderMap, HeaderName};
use ipnet::IpNet;

use crate::monitoring;

/// The proxies whose word is taken for the address of a client.
pub struct Proxies {
    trusted: Vec<IpNet>,
    header: Option<HeaderName>,
    warning: Once,
}

impl Proxies {
    pub fn from_env() -> anyhow::Result<Self> {
        let raw = env::var("TRUSTED_PROXIES").unwrap_or_default();
        let networks = match raw.trim() {
            "" => "127.0.0.1,::1",
            "*" => "0.0.0.0/0,::/0",
            list => list,
        };
        let networks = networks.split(',').map(str::trim);
        let networks = networks.filter(|network| !network.is_empty());
        let trusted = networks.map(|network| {
            let address = || network.parse::<IpAddr>().map(IpNet::from);
            let parsed = network.parse().or_else(|_| address());
            parsed.with_context(|| format!("FATAL: invalid TRUSTED_PROXIES entry {network:?}"))
        });
        let header = env::var("TRUSTED_PROXY_HEADER").unwrap_or_default();
        Ok(Self {
            trusted: trusted.collect::<anyhow::Result<_>>()?,
            header: match header.trim() {
                "" => None,
                name => Some(name.parse().context("invalid TRUSTED_PROXY_HEADER")?),
            },
            warning: Once::new(),
        })
    }

    pub fn trusts(&self, ip: IpAddr) -> bool {
        let ip = ip.to_canonical();
        self.trusted.iter().any(|net| net.contains(&ip))
    }

    /// Who sent a request that came from `peer`.
    pub fn client(&self, peer: IpAddr, headers: &HeaderMap) -> IpAddr {
        let peer = peer.to_canonical();
        if let Some(header) = &self.header
            && let Some(ip) = headers
                .get(header)
                .and_then(|v| v.to_str().ok())
                .and_then(|v| v.trim().parse::<IpAddr>().ok())
        {
            return ip.to_canonical();
        }
        for key in ["x-forwarded-for", "x-real-ip"] {
            // A proxy may add a line of its own instead of extending the client's: all of them count.
            let lines = headers.get_all(key).iter().map(|v| v.to_str());
            let chain = lines.filter_map(Result::ok).collect::<Vec<_>>().join(",");
            if chain.is_empty() {
                continue;
            }
            if !self.trusts(peer) {
                if self.header.is_none() {
                    self.warning.call_once(|| warn_of(peer));
                }
                return peer;
            }
            // Only a trusted hop may identify the address immediately to its left.
            let mut hops = chain.rsplit(',').peekable();
            while let Some(hop) = hops.next() {
                let Ok(ip) = hop.trim().parse::<IpAddr>() else {
                    break;
                };
                let ip = ip.to_canonical();
                if hops.peek().is_none() || !self.trusts(ip) {
                    return ip;
                }
            }
        }
        peer
    }
}

fn warn_of(peer: IpAddr) {
    monitoring::log(&format!(
        "X-Forwarded-For or X-Real-IP received from {peer}, which is not in TRUSTED_PROXIES. \
        The header is ignored, so per-IP rate limits and session client IPs see that address \
        instead of the real client. If {peer} is your proxy or CDN, add its range to TRUSTED_PROXIES."
    ));
}
