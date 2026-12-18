use super::*;
use reqwest::dns::{Addrs, Name, Resolve, Resolving};
use std::net::ToSocketAddrs;

pub fn restricted() -> bool {
    env::var("CLOUD_MODE").as_deref() == Ok("true")
        || env::var("SYNTHETICS_ALLOW_PRIVATE_TARGETS").as_deref() == Ok("false")
}

pub fn private(ip: IpAddr) -> bool {
    match ip.to_canonical() {
        IpAddr::V4(ip) => {
            let [a, b, ..] = ip.octets();
            ip.is_private()
                || ip.is_loopback()
                || ip.is_link_local()
                || a == 0
                || (a == 100 && (64..128).contains(&b))
                || ip.octets()[..3] == [224, 0, 0]
        }
        IpAddr::V6(ip) => {
            let [a, b, ..] = ip.octets();
            ip.is_loopback()
                || ip.is_unspecified()
                || ip.is_unique_local()
                || ip.is_unicast_link_local()
                || (a == 255 && matches!(b & 15, 1 | 2))
        }
    }
}

pub fn validate(url: &url::Url) -> Result<()> {
    let host = url.host_str().unwrap_or_default().trim_matches(['[', ']']);
    let unresolved = || validation(&format!("The host {host:?} could not be resolved."));
    let addresses = (host, 0)
        .to_socket_addrs()
        .map_err(|_| unresolved())?
        .collect::<Vec<_>>();
    if addresses.is_empty() {
        return Err(unresolved());
    }
    if addresses.iter().any(|a| private(a.ip())) {
        return Err(validation("The URL must point at a public address."));
    }
    Ok(())
}

// Personal contact methods may not point at the server's own network unless the operator allows it.
pub fn outbound(raw: &str) -> Result<()> {
    if env::var("ALLOW_PRIVATE_NOTIFICATION_TARGETS").as_deref() == Ok("true") {
        return Ok(());
    }
    let url = url::Url::parse(raw.trim()).map_err(|_| validation("The URL is not valid."))?;
    if !matches!(url.scheme(), "http" | "https") {
        return Err(validation("The URL must start with http:// or https://."));
    }
    if url.host_str().unwrap_or_default().is_empty() {
        return Err(validation("The URL is missing a host."));
    }
    validate(&url)
}

// The connector must dial these exact addresses, including after redirects.
pub struct PublicDns;
impl Resolve for PublicDns {
    fn resolve(&self, name: Name) -> Resolving {
        Box::pin(async move {
            let addresses = tokio::net::lookup_host((name.as_str(), 0))
                .await?
                .collect::<Vec<_>>();
            if addresses.is_empty() || addresses.iter().any(|addr| private(addr.ip())) {
                return Err("unresolvable or private address".into());
            }
            Ok(Box::new(addresses.into_iter()) as Addrs)
        })
    }
}

pub fn redirects() -> reqwest::redirect::Policy {
    reqwest::redirect::Policy::custom(|attempt| {
        if attempt.previous().len() >= 10 {
            return attempt.error("too many redirects");
        }
        // IP literals bypass DNS resolution in the HTTP client.
        let blocked = match attempt.url().host() {
            Some(url::Host::Ipv4(ip)) => private(ip.into()),
            Some(url::Host::Ipv6(ip)) => private(ip.into()),
            Some(url::Host::Domain(_)) => false,
            None => true,
        };
        if blocked {
            attempt.error("private address")
        } else {
            attempt.follow()
        }
    })
}
