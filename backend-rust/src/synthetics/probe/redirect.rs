//! Follows the redirects of a probe itself, because its Host header is meant for the monitored site
//! only and its secrets must not leave it.

use std::{net::IpAddr, time::Instant};

use reqwest::{
    Method, StatusCode,
    blocking::{Client, Request, Response},
    header::{
        AUTHORIZATION, CONTENT_ENCODING, CONTENT_LANGUAGE, CONTENT_LOCATION, CONTENT_TYPE, COOKIE,
        HOST, HeaderValue, LOCATION, PROXY_AUTHENTICATE, PROXY_AUTHORIZATION, REFERER,
        WWW_AUTHENTICATE,
    },
};
use url::Url;

use super::tunnel;
use crate::{
    egress,
    synthetics::{
        failure::{self, verb},
        network,
    },
};

const MAX_REDIRECTS: usize = 10;

pub struct Journey<'a> {
    pub client: &'a Client,
    /// The Host header for the site the probe starts at.
    pub host: Option<&'a str>,
    pub follow: bool,
    pub skip_tls_verify: bool,
    pub deadline: Instant,
}

impl Journey<'_> {
    pub fn send(&self, first: Request) -> Result<Response, String> {
        let origin = first.url().clone();
        // One of the probe's own settings stays.
        let refers = !first.headers().contains_key(REFERER);
        let mut next = first;
        for hop in 1.. {
            // The headers and the body of the next request are those of this one.
            let sent = next.try_clone().ok_or("the request cannot be repeated")?;
            let response = self.request(next, &origin)?;
            if !self.follow {
                return Ok(response);
            }
            let Some(location) = target(&response, &sent)? else {
                return Ok(response);
            };
            if hop >= MAX_REDIRECTS {
                let (verb, location) = (verb(sent.method()), location.as_str());
                return Err(format!("{verb} {location:?}: stopped after 10 redirects"));
            }
            let from = sent.url().clone();
            next = redirected(sent, response.status(), location, &origin);
            if refers {
                refer(&mut next, &from);
            }
        }
        unreachable!("the loop only ends with a result")
    }

    fn request(&self, mut request: Request, origin: &Url) -> Result<Response, String> {
        let left = self.deadline.saturating_duration_since(Instant::now());
        *request.timeout_mut() = Some(left);
        let (url, method) = (request.url().clone(), request.method().clone());
        let host = self.host.filter(|_| url.origin() == origin.origin());
        if let Some(host) = host.filter(|host| *host != url.authority()) {
            let value = HeaderValue::from_str(host).map_err(|error| error.to_string())?;
            request.headers_mut().insert(HOST, value);
            self.pass_proxy(&mut request)
                .map_err(|error| format!("{} {:?}: {error}", verb(&method), url.as_str()))?;
        }
        let response = self.client.execute(request);
        response.map_err(|error| failure::describe(error, &method, &url))
    }

    /// An HTTP proxy connects to the host it reads in the Host header of a plain request, so one with
    /// another Host goes through a tunnel to the address.
    fn pass_proxy(&self, request: &mut Request) -> Result<(), String> {
        if request.url().scheme() != "http" || network::restricted() {
            return Ok(());
        }
        let Some(proxy) = egress::proxy_for(request.url()) else {
            return Ok(());
        };
        // A SOCKS proxy is told the address anyway.
        if proxy.scheme().starts_with("socks") {
            return Ok(());
        }
        let authorization = request.headers_mut().remove(PROXY_AUTHORIZATION);
        let route = tunnel::Route {
            proxy: &proxy,
            target: tunnel::address(request.url()),
            authorization: authorization.as_ref().and_then(|value| value.to_str().ok()),
            skip_tls_verify: self.skip_tls_verify,
            deadline: self.deadline,
        };
        let port = route.open()?;
        let url = request.url_mut();
        url.set_host(Some("127.0.0.1"))
            .map_err(|error| error.to_string())?;
        url.set_port(Some(port))
            .map_err(|()| "no port".to_owned())?;
        Ok(())
    }
}

/// Where an answer leads, if it is a redirect.
fn target(response: &Response, sent: &Request) -> Result<Option<Url>, String> {
    let redirect = matches!(
        response.status(),
        StatusCode::MOVED_PERMANENTLY
            | StatusCode::FOUND
            | StatusCode::SEE_OTHER
            | StatusCode::TEMPORARY_REDIRECT
            | StatusCode::PERMANENT_REDIRECT
    );
    let location = response.headers().get(LOCATION);
    let Some(location) = location.filter(|value| redirect && !value.is_empty()) else {
        return Ok(None);
    };
    let location = String::from_utf8_lossy(location.as_bytes());
    let verb = verb(sent.method());
    let url = sent.url().join(&location).map_err(|error| {
        let from = sent.url().as_str();
        format!("{verb} {from:?}: failed to parse Location header {location:?}: {error}")
    })?;
    if !matches!(url.scheme(), "http" | "https") {
        let (url, scheme) = (url.as_str(), url.scheme());
        return Err(format!(
            "{verb} {url:?}: unsupported protocol scheme {scheme:?}"
        ));
    }
    // Names are checked when they are looked up. An address never is.
    let address = match url.host() {
        Some(url::Host::Ipv4(address)) => Some(IpAddr::from(address)),
        Some(url::Host::Ipv6(address)) => Some(IpAddr::from(address)),
        _ => None,
    };
    if let Some(address) = address.filter(|address| network::private(*address))
        && network::restricted()
    {
        let url = url.as_str();
        return Err(format!(
            "{verb} {url:?}: destination \"{address}\" resolves to a private address"
        ));
    }
    Ok(Some(url))
}

/// The request that follows the redirect of `request` to `url`.
fn redirected(mut request: Request, status: StatusCode, url: Url, origin: &Url) -> Request {
    let keeps_method = matches!(
        status,
        StatusCode::TEMPORARY_REDIRECT | StatusCode::PERMANENT_REDIRECT
    );
    if !keeps_method {
        if request.method() != Method::HEAD {
            *request.method_mut() = Method::GET;
        }
        *request.body_mut() = None;
        for name in [
            CONTENT_ENCODING,
            CONTENT_TYPE,
            CONTENT_LANGUAGE,
            CONTENT_LOCATION,
        ] {
            request.headers_mut().remove(name);
        }
    }
    let headers = request.headers_mut();
    // They stay away once the probe left, also if it comes back.
    if !same_site(origin, &url) {
        for name in [
            AUTHORIZATION,
            COOKIE,
            PROXY_AUTHORIZATION,
            WWW_AUTHENTICATE,
            PROXY_AUTHENTICATE,
        ] {
            headers.remove(name);
        }
    }
    *request.url_mut() = url;
    request
}

/// Whether `url` may see the secrets of a request to `origin`: the same host or a subdomain.
fn same_site(origin: &Url, url: &Url) -> bool {
    let (Some(parent), Some(host)) = (origin.host_str(), url.host_str()) else {
        return false;
    };
    if host == parent {
        return true;
    }
    url.domain().is_some() && host.ends_with(&format!(".{parent}"))
}

/// Names the page a request was sent on from, unless that would tell an address with TLS to one without.
fn refer(request: &mut Request, from: &Url) {
    request.headers_mut().remove(REFERER);
    if from.scheme() == "https" && request.url().scheme() == "http" {
        return;
    }
    let mut from = from.clone();
    from.set_fragment(None);
    let cleared = from.set_username("").and_then(|()| from.set_password(None));
    if cleared.is_ok()
        && let Ok(value) = HeaderValue::from_str(from.as_str())
    {
        request.headers_mut().insert(REFERER, value);
    }
}
