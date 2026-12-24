//! Cloudflare Turnstile, which keeps scripts from registering when the instance has a key for it.

use std::{net::IpAddr, time::Duration};

use reqwest::blocking::{Client, Request};
use serde_json::Value;

use crate::{
    egress,
    error::{Result, err, internal},
};

const VERIFY_URL: &str = "https://challenges.cloudflare.com/turnstile/v0/siteverify";

pub fn verify(secret: &str, token: &str, ip: IpAddr) -> Result<()> {
    if token.is_empty() {
        return Err(err(400, "captcha verification required"));
    }
    let failed = || err(400, "captcha verification failed");
    let client = egress::builder()
        .timeout(Duration::from_secs(10))
        .build()
        .map_err(internal)?;
    let request = request(&client, secret, token, ip).map_err(|_| failed())?;
    let verdict: Value = client
        .execute(request)
        .and_then(|response| response.json())
        .map_err(|_| failed())?;
    if verdict["success"] != true {
        return Err(failed());
    }
    Ok(())
}

fn request(client: &Client, secret: &str, token: &str, ip: IpAddr) -> reqwest::Result<Request> {
    let ip = ip.to_string();
    client
        .post(VERIFY_URL)
        .form(&[("secret", secret), ("response", token), ("remoteip", &ip)])
        .build()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_verification_posts_the_siteverify_form() {
        let ip = "203.0.113.7".parse().unwrap();
        let request = request(&Client::new(), "s3cret", "tok en", ip).unwrap();
        assert_eq!(request.method(), "POST");
        assert_eq!(request.url().as_str(), VERIFY_URL);
        assert_eq!(
            request.headers()["content-type"],
            "application/x-www-form-urlencoded"
        );
        let body = request.body().and_then(|body| body.as_bytes()).unwrap();
        assert_eq!(
            std::str::from_utf8(body).unwrap(),
            "secret=s3cret&response=tok+en&remoteip=203.0.113.7"
        );
    }

    #[test]
    fn a_missing_token_is_refused_without_a_request() {
        let refused = verify("s3cret", "", "127.0.0.1".parse().unwrap()).unwrap_err();
        assert_eq!(
            (refused.status(), refused.message()),
            (400, "captcha verification required")
        );
    }
}
