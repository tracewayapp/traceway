use super::*;
use reqwest::dns::{Addrs, Name, Resolve, Resolving};
use std::{
    cell::RefCell,
    collections::HashMap,
    net::{SocketAddr, ToSocketAddrs},
};

/// What is known of the hosts a request names.
#[derive(Default)]
struct Hosts {
    found: HashMap<String, Vec<SocketAddr>>,
    wanted: Option<String>,
}
thread_local! {
    static HOSTS: RefCell<Option<Hosts>> = const { RefCell::new(None) };
}

/// Every address of a host, or none when its name server takes longer than Go gives it.
fn addresses(host: &str) -> Vec<SocketAddr> {
    let (found, answer) = std::sync::mpsc::channel();
    let name = host.to_owned();
    let lookup = std::thread::Builder::new().spawn(move || {
        let _ = found.send((name.as_str(), 0).to_socket_addrs().map(Iterator::collect));
    });
    match lookup.map(|_| answer.recv_timeout(Duration::from_secs(3))) {
        Ok(Ok(Ok(addresses))) => addresses,
        _ => vec![],
    }
}

/// Runs a request that checks a host inside its transaction. The lookup takes as long as the name server
/// of that host likes, and everybody's writes wait for the transaction. So a request that comes to a host
/// nobody has looked up ends there, and starts over with the answer.
pub fn looked_up<T>(request: impl Fn() -> Result<T>) -> Result<T> {
    struct Reset;
    impl Drop for Reset {
        fn drop(&mut self) {
            HOSTS.take();
        }
    }
    let _reset = Reset;
    let mut hosts = Hosts::default();
    loop {
        HOSTS.set(Some(hosts));
        let result = request();
        hosts = HOSTS.take().unwrap_or_default();
        match hosts.wanted.take() {
            Some(host) if result.is_err() => {
                let found = addresses(&host);
                hosts.found.insert(host, found);
            }
            _ => return result,
        }
    }
}

pub fn restricted() -> bool {
    cloud_mode() || env::var("SYNTHETICS_ALLOW_PRIVATE_TARGETS").as_deref() == Ok("false")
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
    let addresses = HOSTS
        .with_borrow_mut(|hosts| match hosts {
            None => Some(addresses(host)),
            Some(hosts) => {
                let found = hosts.found.get(host).cloned();
                if found.is_none() {
                    hosts.wanted = Some(host.into());
                }
                found
            }
        })
        .unwrap_or_default();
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
