use crate::egress;
use crate::{aws, monitoring};
use anyhow::{Context, Result, ensure};
use reqwest::{
    StatusCode,
    blocking::{Client, RequestBuilder, Response},
};
use rusty_s3::{Bucket, S3Action, UrlStyle};
use std::{
    env, fs,
    io::{ErrorKind, Write},
    os::unix::fs::PermissionsExt,
    path::{Component, Path, PathBuf},
    sync::OnceLock,
    thread,
    time::{Duration, Instant},
};

struct S3 {
    bucket: Bucket,
    creds: aws::Provider,
    client: Client,
}
static REMOTE: OnceLock<S3> = OnceLock::new();
const CONNECT_TIMEOUT: Duration = Duration::from_secs(30);
/// For the whole transfer and its repetitions, which the AWS SDK leaves open: a symbol file may be 250 MB.
const TIMEOUT: Duration = Duration::from_secs(300);
/// A repetition sends the address signed for the first attempt.
const VALIDITY: Duration = Duration::from_secs(360);

fn setting(name: &str) -> Option<String> {
    env::var(name).ok().filter(|s| !s.is_empty())
}
fn root() -> PathBuf {
    setting("STORAGE_PATH")
        .unwrap_or_else(|| "storage".into())
        .into()
}
pub fn init() -> Result<()> {
    match setting("STORAGE_TYPE").as_deref() {
        None | Some("local") => return Ok(fs::create_dir_all(root())?),
        Some("s3") => {}
        Some(v) => anyhow::bail!("unknown STORAGE_TYPE: {v}"),
    }
    let name = setting("S3_BUCKET").context("S3_BUCKET is required when STORAGE_TYPE=s3")?;
    let region = setting("S3_REGION").context("S3_REGION is required when STORAGE_TYPE=s3")?;
    let (url, style) = match setting("S3_ENDPOINT") {
        Some(url) => (url, UrlStyle::Path),
        None => aws_address(&name, &region),
    };
    let bucket = Bucket::new(url.parse()?, style, name, region)?;
    let creds = match (setting("S3_ACCESS_KEY"), setting("S3_SECRET_KEY")) {
        (Some(k), Some(s)) => aws::Provider::fixed(k, s),
        _ => aws::Provider::default(),
    };
    // Go's SDK looks for them on first use, so a server without any still starts.
    if let Err(e) = creds.get() {
        monitoring::log(&format!("WARNING: object storage will fail: {e:#}"));
    }
    // The AWS SDK follows only the redirects that keep the method: 307 and 308.
    let client = egress::builder()
        .connect_timeout(CONNECT_TIMEOUT)
        .timeout(TIMEOUT)
        .redirect(reqwest::redirect::Policy::custom(|attempt| {
            if matches!(attempt.status().as_u16(), 307 | 308) && attempt.previous().len() < 10 {
                attempt.follow()
            } else {
                attempt.stop()
            }
        }))
        .build()?;
    ensure!(
        REMOTE
            .set(S3 {
                bucket,
                creds,
                client
            })
            .is_ok(),
        "already configured S3"
    );
    Ok(())
}

// The AWS SDK keeps a bucket whose name cannot be one label of the certificate's wildcard in the path.
fn aws_address(bucket: &str, region: &str) -> (String, UrlStyle) {
    let label = bucket
        .bytes()
        .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'-');
    let style = if label {
        UrlStyle::VirtualHost
    } else {
        UrlStyle::Path
    };
    let suffix = if region.starts_with("cn-") { ".cn" } else { "" };
    (format!("https://s3.{region}.amazonaws.com{suffix}"), style)
}

fn checked(path: &Path) -> Result<&str> {
    ensure!(
        path.file_name().is_some() && path.components().all(|c| matches!(c, Component::Normal(_))),
        "invalid object key"
    );
    path.to_str().context("invalid UTF-8 object key")
}

/// S3 answers 500 or 503 now and then in normal service. The AWS SDK makes three attempts.
fn send(req: RequestBuilder, deleting: bool, timeout: Duration) -> Result<Response> {
    let deadline = Instant::now() + timeout;
    let mut pause = Duration::from_millis(200);
    for last in [false, false, true] {
        let left = deadline.saturating_duration_since(Instant::now());
        let attempt = req.try_clone().context("request cannot be repeated")?;
        let result = attempt.timeout(left).send();
        let again = match &result {
            Ok(res) => res.status().is_server_error() || res.status().as_u16() == 429,
            Err(_) => true,
        };
        if again && !last && Instant::now() + pause < deadline {
            thread::sleep(pause);
            pause *= 4;
            continue;
        }
        let res = result.map_err(reqwest::Error::without_url)?;
        let status = res.status();
        ensure!(
            status.is_success() || (deleting && status == StatusCode::NOT_FOUND),
            "object storage returned {status}"
        );
        return Ok(res);
    }
    unreachable!()
}

/// Whether a read failed because there is no such object.
pub fn not_found(e: &anyhow::Error) -> bool {
    e.downcast_ref::<std::io::Error>()
        .is_some_and(|e| e.kind() == ErrorKind::NotFound)
        || e.to_string().contains("404")
}
pub fn read(key: impl AsRef<Path>) -> Result<Vec<u8>> {
    read_within(key, TIMEOUT)
}
pub fn read_within(key: impl AsRef<Path>, timeout: Duration) -> Result<Vec<u8>> {
    let key = checked(key.as_ref())?;
    if let Some(s) = REMOTE.get() {
        let url = s
            .bucket
            .get_object(Some(&s.creds.get()?), key)
            .sign(VALIDITY);
        return Ok(send(s.client.get(url), false, timeout)?
            .bytes()
            .map_err(reqwest::Error::without_url)?
            .to_vec());
    }
    Ok(fs::read(root().join(key))?)
}
fn put(file: &Path, data: &[u8]) -> Result<()> {
    let dir = file.parent().context("missing object parent")?;
    fs::create_dir_all(dir)?;
    // The mode os.WriteFile gives, not a temporary file's 0600: the next server on this
    // directory may run as another user.
    let mut tmp = tempfile::Builder::new()
        .permissions(fs::Permissions::from_mode(0o644))
        .tempfile_in(dir)?;
    tmp.write_all(data)?;
    tmp.persist(file)?;
    Ok(())
}
pub fn write(key: impl AsRef<Path>, data: &[u8]) -> Result<()> {
    let key = checked(key.as_ref())?;
    if let Some(s) = REMOTE.get() {
        let url = s
            .bucket
            .put_object(Some(&s.creds.get()?), key)
            .sign(VALIDITY);
        send(
            s.client
                .put(url)
                .header("Content-Type", "application/json")
                .body(data.to_vec()),
            false,
            TIMEOUT,
        )?;
    } else {
        put(&root().join(key), data)?;
    }
    Ok(())
}
pub fn delete(key: impl AsRef<Path>) -> Result<()> {
    let key = checked(key.as_ref())?;
    if let Some(s) = REMOTE.get() {
        let url = s
            .bucket
            .delete_object(Some(&s.creds.get()?), key)
            .sign(VALIDITY);
        send(s.client.delete(url), true, TIMEOUT)?;
    } else if let Err(e) = fs::remove_file(root().join(key))
        && e.kind() != ErrorKind::NotFound
    {
        return Err(e.into());
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn buckets_are_addressed_like_the_aws_sdk() {
        for (name, region, want) in [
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
            assert_eq!(bucket.object_url("a").as_str(), want);
        }
    }

    #[test]
    fn a_stored_file_is_readable_by_others() {
        let dir = tempfile::tempdir().unwrap();
        put(&dir.path().join("stored"), b"{}").unwrap();
        fs::write(dir.path().join("plain"), b"{}").unwrap();
        let mode = |name| {
            let file = fs::metadata(dir.path().join(name)).unwrap();
            file.permissions().mode() & 0o644
        };
        assert_eq!(mode("stored"), mode("plain"));
    }
}
