//! A bucket of S3, or of a service that speaks its protocol.

use std::{
    io, thread,
    time::{Duration, Instant},
};

use anyhow::{Context, Result};
use reqwest::{
    StatusCode,
    blocking::{Client, RequestBuilder, Response},
    redirect,
};
use rusty_s3::{Bucket, S3Action, UrlStyle};

use crate::{config::text, egress, monitoring, storage::aws};

const CONNECT_TIMEOUT: Duration = Duration::from_secs(30);
/// How long a signed address is good for. The attempts of a request share one.
const VALIDITY: Duration = Duration::from_secs(360);
const ATTEMPTS: u32 = 3;
const FIRST_PAUSE: Duration = Duration::from_millis(200);
const MAX_REDIRECTS: usize = 10;

pub struct Store {
    bucket: Bucket,
    credentials: aws::Provider,
    client: Client,
}

impl Store {
    pub fn from_environment() -> Result<Self> {
        let required =
            |name| text(name).with_context(|| format!("{name} is required when STORAGE_TYPE=s3"));
        let name = required("S3_BUCKET")?;
        let region = required("S3_REGION")?;
        let (url, style) = match text("S3_ENDPOINT") {
            Some(url) => (url, UrlStyle::Path),
            None => aws_address(&name, &region),
        };
        let credentials = match (text("S3_ACCESS_KEY"), text("S3_SECRET_KEY")) {
            (Some(id), Some(secret)) => aws::Provider::fixed(id, secret),
            _ => aws::Provider::default(),
        };
        // The rest of the server is of use without them, and a role may be granted later.
        if let Err(e) = credentials.get() {
            monitoring::log(&format!("WARNING: object storage will fail: {e:#}"));
        }
        let client = egress::builder()
            .connect_timeout(CONNECT_TIMEOUT)
            .redirect(redirect::Policy::custom(follow))
            .build()?;
        Ok(Self {
            bucket: Bucket::new(url.parse()?, style, name, region)?,
            credentials,
            client,
        })
    }

    pub fn read(&self, key: &str, timeout: Duration) -> Result<Vec<u8>> {
        let credentials = self.credentials.get()?;
        let url = self.bucket.get_object(Some(&credentials), key);
        let object = send(self.client.get(url.sign(VALIDITY)), timeout)?;
        Ok(object
            .bytes()
            .map_err(reqwest::Error::without_url)?
            .to_vec())
    }

    pub fn write(&self, key: &str, data: Vec<u8>, timeout: Duration) -> Result<()> {
        let credentials = self.credentials.get()?;
        let url = self.bucket.put_object(Some(&credentials), key);
        let request = self
            .client
            .put(url.sign(VALIDITY))
            .header("Content-Type", "application/json")
            .body(data);
        send(request, timeout).map(drop)
    }

    pub fn delete(&self, key: &str, timeout: Duration) -> Result<()> {
        let credentials = self.credentials.get()?;
        let url = self.bucket.delete_object(Some(&credentials), key);
        send(self.client.delete(url.sign(VALIDITY)), timeout).map(drop)
    }
}

/// The certificate of the bucket addresses covers one label, so a name with a dot goes in the path.
fn aws_address(bucket: &str, region: &str) -> (String, UrlStyle) {
    let is_label = bucket
        .bytes()
        .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'-');
    let style = if is_label {
        UrlStyle::VirtualHost
    } else {
        UrlStyle::Path
    };
    let suffix = if region.starts_with("cn-") { ".cn" } else { "" };
    (format!("https://s3.{region}.amazonaws.com{suffix}"), style)
}

/// Only the redirects that repeat the request as it was: the others turn an upload into a download.
fn follow(attempt: redirect::Attempt) -> redirect::Action {
    let repeats = matches!(
        attempt.status(),
        StatusCode::TEMPORARY_REDIRECT | StatusCode::PERMANENT_REDIRECT
    );
    if repeats && attempt.previous().len() < MAX_REDIRECTS {
        attempt.follow()
    } else {
        attempt.stop()
    }
}

/// Repeats a request that failed: S3 answers 500 and 503 now and then in normal service.
fn send(request: RequestBuilder, timeout: Duration) -> Result<Response> {
    let deadline = Instant::now() + timeout;
    let mut pause = FIRST_PAUSE;
    let mut attempts = 1;
    let result = loop {
        let left = deadline.saturating_duration_since(Instant::now());
        let attempt = request.try_clone().context("a request that streams")?;
        let result = attempt.timeout(left).send();
        let is_temporary = result.as_ref().map_or(true, |response| {
            let status = response.status();
            status.is_server_error() || status == StatusCode::TOO_MANY_REQUESTS
        });
        if !is_temporary || attempts == ATTEMPTS || Instant::now() + pause >= deadline {
            break result;
        }
        thread::sleep(pause);
        pause *= 4;
        attempts += 1;
    };
    let response = result.map_err(reqwest::Error::without_url)?;
    let status = response.status();
    if status.is_success() {
        return Ok(response);
    }
    let kind = match status {
        StatusCode::NOT_FOUND => io::ErrorKind::NotFound,
        _ => io::ErrorKind::Other,
    };
    Err(io::Error::new(kind, format!("object storage returned {status}")).into())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_bucket_has_a_host_of_its_own_when_its_name_allows() {
        for (name, region, expected) in [
            (
                "logs",
                "us-east-1",
                "https://logs.s3.us-east-1.amazonaws.com/a",
            ),
            (
                "my.logs",
                "eu-west-1",
                "https://s3.eu-west-1.amazonaws.com/my.logs/a",
            ),
            (
                "logs",
                "cn-north-1",
                "https://logs.s3.cn-north-1.amazonaws.com.cn/a",
            ),
        ] {
            let (url, style) = aws_address(name, region);
            let bucket = Bucket::new(url.parse().unwrap(), style, name, region).unwrap();
            assert_eq!(bucket.object_url("a").as_str(), expected);
        }
    }
}
