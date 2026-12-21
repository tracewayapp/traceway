use super::*;
use axum::http::{HeaderMap, HeaderName};
use ipnet::IpNet;
use std::sync::Once;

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
        let mut trusted = vec![];
        for item in networks.split(',').map(str::trim).filter(|s| !s.is_empty()) {
            trusted.push(
                item.parse::<IpNet>()
                    .or_else(|_| item.parse::<IpAddr>().map(IpNet::from))
                    .map_err(|_| {
                        anyhow::anyhow!("FATAL: invalid TRUSTED_PROXIES entry {item:?}")
                    })?,
            );
        }
        let header = env::var("TRUSTED_PROXY_HEADER")
            .ok()
            .filter(|s| !s.is_empty())
            .map(|s| s.parse())
            .transpose()?;
        Ok(Self {
            trusted,
            header,
            warning: Once::new(),
        })
    }
    fn trusts(&self, ip: IpAddr) -> bool {
        self.trusted.iter().any(|net| net.contains(&ip))
    }
    pub fn client(&self, peer: IpAddr, headers: &HeaderMap) -> IpAddr {
        if let Some(header) = &self.header
            && let Some(ip) = headers
                .get(header)
                .and_then(|v| v.to_str().ok())
                .and_then(|v| v.trim().parse().ok())
        {
            return ip;
        }
        for key in ["x-forwarded-for", "x-real-ip"] {
            // A proxy may add a line of its own instead of extending the client's: all of them count.
            let lines = headers.get_all(key).iter().map(|v| v.to_str());
            let chain = lines
                .filter_map(std::result::Result::ok)
                .collect::<Vec<_>>()
                .join(",");
            if chain.is_empty() {
                continue;
            }
            if !self.trusts(peer) {
                if self.header.is_none() {
                    self.warning.call_once(||monitoring::log(&format!("X-Forwarded-For or X-Real-IP received from {peer}, which is not in TRUSTED_PROXIES. The header is ignored, so per-IP rate limits and session client IPs see that address instead of the real client. If {peer} is your proxy or CDN, add its range to TRUSTED_PROXIES.")));
                }
                return peer;
            }
            // Only a trusted hop may identify the address immediately to its left.
            let mut hops = chain.rsplit(',').peekable();
            while let Some(hop) = hops.next() {
                let Ok(ip) = hop.trim().parse::<IpAddr>() else {
                    break;
                };
                if hops.peek().is_none() || !self.trusts(ip) {
                    return ip;
                }
            }
        }
        peer
    }
}
