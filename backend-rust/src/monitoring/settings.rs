//! Where self-monitoring sends its telemetry, and the name it sends it under.

use std::{collections::BTreeMap, env, fs};

use opentelemetry_proto::tonic::resource::v1::Resource;
use percent_encoding::percent_decode_str;
use url::Url;

use super::wire::string;

/// Reads `<project token>@<instance URL>`, as every Traceway SDK does. The URL may be a bare host, and
/// may end in the path of an endpoint, which is left out.
pub fn connection(raw: &str) -> Result<(String, String), String> {
    let (token, address) = raw
        .split_once('@')
        .map(|(token, address)| (token.trim(), address.trim()))
        .filter(|(token, _)| !token.is_empty())
        .ok_or("self-monitoring connection string must look like <project token>@<instance URL>")?;
    let mut url = instance(address).ok_or_else(|| {
        format!("self-monitoring connection string has an invalid instance URL {address:?}")
    })?;
    url.set_query(None);
    url.set_fragment(None);
    let path = url.path().trim_end_matches('/');
    let prefix = ["/api/report", "/api/otel", "/api"]
        .iter()
        .find_map(|endpoint| path.strip_suffix(endpoint))
        .unwrap_or(path)
        .to_owned();
    url.set_path(&prefix);
    Ok((token.into(), url.as_str().trim_end_matches('/').into()))
}

fn instance(address: &str) -> Option<Url> {
    let url = if address.contains("://") {
        Url::parse(address)
    } else {
        // Nobody has a certificate for this machine, or for it as an Android emulator sees it.
        Url::parse(&format!("http://{address}")).and_then(|url| match url.host_str() {
            Some("localhost" | "127.0.0.1" | "10.0.2.2" | "[::1]") => Ok(url),
            _ => Url::parse(&format!("https://{address}")),
        })
    };
    url.ok()
        .filter(|url| matches!(url.scheme(), "http" | "https") && url.has_host())
}

/// What describes this process, and its service name: `OTEL_SERVICE_NAME`, the one in
/// `OTEL_RESOURCE_ATTRIBUTES`, `service`, or the name of the machine.
pub fn resource(service: Option<&str>) -> (Resource, String) {
    let mut attributes = BTreeMap::from([
        (
            "service.name".to_owned(),
            service
                .filter(|name| !name.is_empty())
                .map_or_else(hostname, str::to_owned),
        ),
        ("telemetry.sdk.language".into(), "rust".into()),
        ("telemetry.sdk.name".into(), "traceway".into()),
        ("telemetry.sdk.version".into(), crate::VERSION.into()),
    ]);
    for pair in env::var("OTEL_RESOURCE_ATTRIBUTES")
        .unwrap_or_default()
        .split(',')
    {
        if let Some((key, value)) = pair.split_once('=')
            && !key.trim().is_empty()
        {
            let value = percent_decode_str(value.trim()).decode_utf8_lossy();
            attributes.insert(key.trim().into(), value.into_owned());
        }
    }
    if let Ok(name) = env::var("OTEL_SERVICE_NAME")
        && !name.trim().is_empty()
    {
        attributes.insert("service.name".into(), name.trim().into());
    }
    let service = attributes["service.name"].clone();
    let attributes = attributes
        .iter()
        .map(|(key, value)| string(key, value.as_str()))
        .collect();
    (
        Resource {
            attributes,
            ..Default::default()
        },
        service,
    )
}

fn hostname() -> String {
    let name = fs::read_to_string("/proc/sys/kernel/hostname")
        .or_else(|_| fs::read_to_string("/etc/hostname"))
        .unwrap_or_default();
    match name.trim().split('.').next() {
        Some(host) if !host.is_empty() => host.into(),
        _ => "unknown".into(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn connection_strings() {
        for (raw, want) in [
            ("tok@localhost:8082/api/report", "tok http://localhost:8082"),
            (
                " tok @ example.com/api/otel/?x=1#y ",
                "tok https://example.com",
            ),
            ("tok@10.0.2.2:8080/sub/api", "tok http://10.0.2.2:8080/sub"),
            ("tok@https://api/", "tok https://api"),
            ("tok@[::1]:9/x/", "tok http://[::1]:9/x"),
        ] {
            let (token, base) = connection(raw).unwrap();
            assert_eq!(format!("{token} {base}"), want);
        }
        assert!(connection("@host").is_err());
        assert_eq!(
            connection("tok@ftp://host").unwrap_err(),
            "self-monitoring connection string has an invalid instance URL \"ftp://host\""
        );
    }
}
