//! Which hosts monitors and personal contact methods may reach.

use std::{
    env,
    net::{IpAddr, SocketAddr, ToSocketAddrs},
    sync::mpsc,
    thread,
    time::Duration,
};

use reqwest::dns::{Addrs, Name, Resolve, Resolving};
use url::Url;

use crate::{
    config::cloud_mode,
    error::{Result, validation},
};

const LOOKUP_TIMEOUT: Duration = Duration::from_secs(3);

/// Every address of a host, or none when its name server takes too long.
fn addresses(host: &str) -> Vec<SocketAddr> {
    let (found, answer) = mpsc::channel();
    let name = host.to_owned();
    let lookup = thread::Builder::new().spawn(move || {
        let _ = found.send((name.as_str(), 0).to_socket_addrs().map(Iterator::collect));
    });
    match lookup.map(|_| answer.recv_timeout(LOOKUP_TIMEOUT)) {
        Ok(Ok(Ok(addresses))) => addresses,
        _ => vec![],
    }
}

/// Whether monitors may only reach public addresses.
pub fn restricted() -> bool {
    cloud_mode() || env::var("SYNTHETICS_ALLOW_PRIVATE_TARGETS").is_ok_and(|allow| allow == "false")
}

pub fn private(ip: IpAddr) -> bool {
    match ip.to_canonical() {
        IpAddr::V4(ip) => {
            let [a, b, c, _] = ip.octets();
            ip.is_private()
                || ip.is_loopback()
                || ip.is_link_local()
                || a == 0
                || (a == 100 && (64..128).contains(&b))
                || [a, b, c] == [224, 0, 0]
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

/// Refuses an address whose host is in a private network or unknown. The lookup takes as long as the
/// name server of that host likes, so nobody may do this inside a transaction.
pub fn validate(url: &Url) -> Result<()> {
    let host = url.host_str().unwrap_or_default().trim_matches(['[', ']']);
    let addresses = addresses(host);
    if addresses.is_empty() {
        return Err(validation(&format!(
            "The host {host:?} could not be resolved."
        )));
    }
    if addresses.iter().any(|address| private(address.ip())) {
        return Err(validation("The URL must point at a public address."));
    }
    Ok(())
}

pub fn private_notifications_allowed() -> bool {
    env::var("ALLOW_PRIVATE_NOTIFICATION_TARGETS").is_ok_and(|allow| allow == "true")
}

/// Refuses a personal contact method that points at the server's own network, unless the operator
/// allows it.
pub fn outbound(raw: &str) -> Result<()> {
    if private_notifications_allowed() {
        return Ok(());
    }
    let url = Url::parse(raw.trim()).map_err(|_| validation("The URL is not valid."))?;
    if !matches!(url.scheme(), "http" | "https") {
        return Err(validation("The URL must start with http:// or https://."));
    }
    if url.host_str().unwrap_or_default().is_empty() {
        return Err(validation("The URL is missing a host."));
    }
    validate(&url)
}

/// Resolves names for a client that may only reach public addresses. The client dials the very
/// addresses that were checked, also after a redirect.
pub struct PublicDns;

impl Resolve for PublicDns {
    fn resolve(&self, name: Name) -> Resolving {
        Box::pin(async move {
            let addresses: Vec<_> = tokio::net::lookup_host((name.as_str(), 0)).await?.collect();
            if addresses.is_empty() || addresses.iter().any(|addr| private(addr.ip())) {
                return Err("unresolvable or private address".into());
            }
            Ok(Box::new(addresses.into_iter()) as Addrs)
        })
    }
}
