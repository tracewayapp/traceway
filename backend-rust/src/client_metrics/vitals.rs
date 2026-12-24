//! The measurements a browser sends as events.

use std::net::IpAddr;

use chrono::Utc;

use super::{Fields, Measurement, Source};
use crate::{app::App, unwind::Lock};

/// The path of a page URL. Its query and fragment would make every visit its own series.
fn url_path(raw: &str) -> String {
    let base = url::Url::parse("http://page.invalid").expect("a valid URL");
    match base.join(raw) {
        Ok(page) if !page.cannot_be_a_base() => page.path().to_owned(),
        _ => String::new(),
    }
}

/// One number a browser SDK event carries.
pub struct Vital {
    name: String,
    value: f64,
    ts: u64,
    fields: Fields,
}

/// The measurements an event carries: each metric, the attribute with its value and those that become
/// its dimensions. A client that sends its own metrics has them there.
pub fn vitals(event: &str, ts: u64, resource: &Fields, attributes: &Fields) -> Vec<Vital> {
    if resource
        .get("traceway.metrics")
        .is_some_and(|m| m == "aggregated")
    {
        return Vec::new();
    }
    let vital;
    let measured: &[(&str, &str, &[&str])] = match event {
        "browser.web_vital" => {
            let Some(name) = attributes.get("browser.web_vital.name") else {
                return Vec::new();
            };
            vital = format!("browser.web_vital.{}", name.to_lowercase());
            &[(&vital, "value", &["rating", "navigation_type"])]
        }
        "browser.long_task" => &[("browser.long_task.duration", "duration", &["type"])],
        "browser.route_timing" => &[(
            "browser.route_timing.duration",
            "duration",
            &["outcome", "type"],
        )],
        "browser.navigation_timing" => &[
            ("browser.page_load.duration", "load_event_end", &[]),
            (
                "browser.page_load.dom_content_loaded",
                "dom_content_loaded_event_end",
                &[],
            ),
        ],
        _ => &[],
    };
    let attribute = |key: &str| attributes.get(&format!("{event}.{key}"));
    let path = attributes.get("url.full").map(|url| url_path(url));
    let found = measured.iter().filter_map(|(name, value, dimensions)| {
        let value = attribute(value)?.parse::<f64>().ok()?;
        let dimensions = dimensions
            .iter()
            .filter_map(|key| Some((key.to_string(), attribute(key)?.clone())));
        let path = path
            .iter()
            .map(|path| ("url.path".to_owned(), path.clone()));
        let fields = dimensions
            .chain(path)
            .filter(|(_, value)| !value.is_empty());
        (value.is_finite() && value >= 0.).then(|| Vital {
            name: name.to_string(),
            value,
            ts,
            fields: fields.collect(),
        })
    });
    found.collect()
}

/// Records the vitals of an upload whose log records are stored, by resource.
pub fn observe(
    app: &App,
    project: &str,
    ip: IpAddr,
    country: &str,
    vitals: Vec<(Fields, Vec<Vital>)>,
) {
    if vitals.is_empty() {
        return;
    }
    let mut pipeline = app.client_metrics.guard();
    for (resource, found) in vitals {
        let source = Source {
            project,
            resource: &resource,
            now: Utc::now().timestamp_millis(),
            ip,
            country,
        };
        for vital in found {
            let value = Measurement::Event(vital.value);
            pipeline.add(&source, &vital.name, vital.ts, vital.fields, value);
        }
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn a_page_goes_by_its_path() {
        for (page, path) in [
            ("https://x.io/items/1?secret=x#cart", "/items/1"),
            ("https://x.io", "/"),
            ("/checkout?step=2", "/checkout"),
            ("https://x.io/a%20b", "/a%20b"),
            ("mailto:me@x.io", ""),
            ("https://x.io/café/a b", "/caf%C3%A9/a%20b"),
            ("https://x.io/a%2Fb", "/a%2Fb"),
            ("https://x.io/[id]", "/[id]"),
            ("//x.io/a", "/a"),
        ] {
            assert_eq!(super::url_path(page), path, "{page}");
        }
    }
}
