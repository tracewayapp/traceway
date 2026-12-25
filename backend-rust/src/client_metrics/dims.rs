//! The dimensions of a series: which ones a metric has, and how many values of each. What is over a
//! cap is stored as "other", so that no client can fill the store with series.

use std::{
    collections::{HashMap, HashSet},
    hash::{BuildHasher, BuildHasherDefault, DefaultHasher},
    sync::LazyLock,
};

use regex::Regex;

use super::{
    Fields,
    catalog::{allowed, catalog, resource_cap},
    counts_users,
};

/// Series of a metric in a day before a new one loses its widest dimensions.
pub(super) const SERIES_BUDGET: usize = 5000;
/// Metrics of its own a project can have.
const CUSTOM_METRICS: usize = 50;
/// Dimensions of its own a metric can have, and a project for all metrics.
const CUSTOM_KEYS: usize = 2;
const CUSTOM_VALUES: usize = 50;
/// The most bytes a key or a value has.
const MAX_LENGTH: usize = 64;
/// The most parts of a path that are kept.
const MAX_PARTS: usize = 6;
/// Bounds what waits while the main database is down.
const MAX_PENDING: usize = 4096;

const OTHER: &str = "other";

/// The path of a page or a route, without what differs from visit to visit.
/// js-client's `core/src/metrics/route.ts` must do the same.
fn path(raw: &str) -> String {
    static IDENTIFIER: LazyLock<Regex> = LazyLock::new(|| {
        Regex::new(r"(?i)^[0-9]+$|^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$|%[0-7][0-9a-f]")
            .unwrap()
    });
    static TOKEN: LazyLock<Regex> =
        LazyLock::new(|| Regex::new(r"(?i)^[0-9a-f]{8,}$|^[a-z0-9_=.~\-]{20,}$").unwrap());
    let is_id = |part: &str| {
        let has_digit = part.bytes().any(|b| b.is_ascii_digit());
        IDENTIFIER.is_match(part) || has_digit && TOKEN.is_match(part)
    };
    // The question mark of a route's optional parameter (/users/:id?/posts) starts no query.
    let is_optional = |at: usize| {
        let part = raw[..at].rsplit('/').next().unwrap_or_default();
        part.starts_with(':') && raw[at + 1..].starts_with('/')
    };
    let mut ends = raw.match_indices(['#', '?']);
    let end = ends.find(|&(at, mark)| mark == "#" || !is_optional(at));
    let raw = &raw[..end.map_or(raw.len(), |(at, _)| at)];

    let parts = raw.split('/').filter(|part| !part.is_empty());
    let parts = parts.map(|part| if is_id(part) { ":id" } else { part });
    let mut parts: Vec<_> = parts.take(MAX_PARTS + 1).collect();
    let mut is_cut = parts.len() > MAX_PARTS;
    parts.truncate(MAX_PARTS);
    loop {
        let mut path = format!("/{}{}", parts.join("/"), if is_cut { "/*" } else { "" });
        if path.len() <= MAX_LENGTH || parts.len() <= 1 {
            path.truncate(path.floor_char_boundary(MAX_LENGTH));
            return path;
        }
        is_cut = true;
        parts.pop();
    }
}

/// What a guard admitted, as replicas share it and a restart reads it back: the day, or 0 for a
/// registration that outlives it, the scope and the value.
pub(super) type Entry = (i64, String, String);

/// What a project's metrics have been seen with.
#[derive(Default)]
pub(super) struct Guard {
    day: i64,
    /// The values of each dimension today.
    values: HashMap<String, HashSet<String>>,
    /// The hashes of the dimensions of each metric's series today.
    series: HashMap<String, HashSet<u64>>,
    /// The dimensions the project has on all its metrics.
    globals: HashSet<String>,
    /// The project's own metrics and their dimensions.
    custom: HashMap<String, HashSet<String>>,
    pending: Vec<Entry>,
}

/// Adds a value to those that were seen, unless there are too many. A new one is noted for the other
/// replicas.
fn admit(
    seen: &mut HashSet<String>,
    value: &str,
    cap: usize,
    pending: &mut Vec<Entry>,
    (day, scope): (i64, &str),
) -> bool {
    if seen.contains(value) {
        return true;
    }
    if seen.len() >= cap {
        return false;
    }
    seen.insert(value.into());
    note(pending, (day, scope.into(), value.into()));
    true
}

fn note(pending: &mut Vec<Entry>, entry: Entry) {
    if pending.len() < MAX_PENDING {
        pending.push(entry);
    }
}

fn hash(dims: &Fields) -> u64 {
    BuildHasherDefault::<DefaultHasher>::default().hash_one(dims)
}

impl Guard {
    fn roll(&mut self, day: i64) {
        if self.day != day {
            self.day = day;
            self.series.clear();
            self.values.clear();
        }
    }

    pub fn take_pending(&mut self) -> Vec<Entry> {
        std::mem::take(&mut self.pending)
    }

    /// Adds what another replica, or this one before a restart, admitted. It is kept past its cap
    /// too: refusing it here would split one series in two.
    pub fn merge(&mut self, day: i64, scope: &str, value: String) {
        self.roll(day);
        match scope.split_once(':') {
            None if scope == "metric" => {
                self.custom.entry(value).or_default();
            }
            None if scope == "global_key" => {
                self.globals.insert(value);
            }
            Some(("metric_key", name)) => {
                self.custom.entry(name.into()).or_default().insert(value);
            }
            Some(("dim", scope)) => {
                self.values.entry(scope.into()).or_default().insert(value);
            }
            _ => {}
        }
    }

    /// Counts the stored series of a metric, whoever wrote them.
    pub fn count(&mut self, day: i64, name: String, stored: &[Fields]) {
        self.roll(day);
        let series = self.series.entry(name).or_default();
        series.extend(stored.iter().map(hash));
    }

    /// The dimensions a measurement is stored with, or none when the metric is one too many or has
    /// too many series.
    pub fn resolve(
        &mut self,
        name: &str,
        resource: &Fields,
        attributes: &Fields,
        country: &str,
        day: i64,
    ) -> Option<Fields> {
        self.roll(day);
        let is_listed = catalog(name).is_some();
        if !is_listed && !self.admit_metric(name) {
            return None;
        }
        let mut dims = Fields::new();
        for (key, value) in resource {
            if let Some(cap) = resource_cap(key).or_else(|| self.global_cap(key)) {
                dims.extend(self.dimension(name, key, value, cap));
            }
        }
        if let Some(service) = resource.get("service.name") {
            dims.extend(self.dimension(name, "server_name", service, 20));
        }
        for (key, value) in attributes {
            let is_shared =
                resource_cap(key).is_some() || key == "country" || key.starts_with("custom.");
            if is_shared || value.is_empty() {
                continue;
            }
            if is_listed {
                if let Some(cap) = attribute_cap(name, key) {
                    let value = if key == "url.path" {
                        &path(value)
                    } else {
                        value
                    };
                    dims.extend(self.dimension(name, key, value, cap));
                }
            } else if self.admit_key(name, key) {
                let scope = format!("{name}/{key}");
                let value = self.value(&scope, value, CUSTOM_VALUES);
                dims.extend(value.map(|value| (key.clone(), value)));
            }
        }
        if !country.is_empty() {
            dims.insert("country".into(), country.into());
        }
        self.fold(name, dims)
    }

    fn admit_metric(&mut self, name: &str) -> bool {
        static NAME: LazyLock<Regex> =
            LazyLock::new(|| Regex::new(r"^[a-z][a-z0-9_.]{0,62}$").unwrap());
        if self.custom.contains_key(name) {
            return true;
        }
        let mut reserved = ["browser.", "app.", "custom.", "traceway."].iter();
        if self.custom.len() >= CUSTOM_METRICS
            || !NAME.is_match(name)
            || reserved.any(|prefix| name.starts_with(prefix))
        {
            return false;
        }
        self.custom.insert(name.into(), HashSet::new());
        note(&mut self.pending, (0, "metric".into(), name.into()));
        true
    }

    fn admit_key(&mut self, name: &str, key: &str) -> bool {
        let keys = self.custom.entry(name.into()).or_default();
        let scope = format!("metric_key:{name}");
        key.len() <= MAX_LENGTH && admit(keys, key, CUSTOM_KEYS, &mut self.pending, (0, &scope))
    }

    /// How many values one of the project's own dimensions keeps.
    fn global_cap(&mut self, key: &str) -> Option<usize> {
        static KEY: LazyLock<Regex> =
            LazyLock::new(|| Regex::new(r"^custom\.[a-z][a-z0-9_]{0,31}$").unwrap());
        let is_admitted = KEY.is_match(key)
            && admit(
                &mut self.globals,
                key,
                CUSTOM_KEYS,
                &mut self.pending,
                (0, "global_key"),
            );
        is_admitted.then_some(CUSTOM_VALUES)
    }

    fn dimension(
        &mut self,
        name: &str,
        key: &str,
        value: &str,
        cap: usize,
    ) -> Option<(String, String)> {
        let value = match allowed(name, key) {
            Some(known) if known.split(' ').any(|known| known == value) => value.to_owned(),
            Some(_) if value.is_empty() => return None,
            Some(_) => OTHER.into(),
            None => self.value(key, value, cap)?,
        };
        Some((key.to_owned(), value))
    }

    /// What a value is stored as. An empty one is none.
    fn value(&mut self, scope: &str, value: &str, cap: usize) -> Option<String> {
        if value.is_empty() {
            return None;
        }
        let seen = self.values.entry(scope.into()).or_default();
        let scope = format!("dim:{scope}");
        let is_admitted = value.len() <= MAX_LENGTH
            && admit(seen, value, cap, &mut self.pending, (self.day, &scope));
        Some(if is_admitted { value } else { OTHER }.into())
    }

    /// Over the budget a new series loses its widest dimensions first. Folded series get room of their
    /// own, up to twice the budget of a metric.
    fn fold(&mut self, name: &str, mut dims: Fields) -> Option<Fields> {
        let series = self.series.entry(name.to_owned()).or_default();
        let used = series.len();
        if used >= SERIES_BUDGET {
            for key in ["target", "script", "url.path", "screen", "host"] {
                if series.contains(&hash(&dims)) {
                    break;
                }
                if let Some(value) = dims.get_mut(key) {
                    *value = OTHER.into();
                }
            }
            if used >= 2 * SERIES_BUDGET && !series.contains(&hash(&dims)) {
                return None;
            }
        }
        series.insert(hash(&dims));
        Some(dims)
    }
}

/// How many values of a measurement's dimension a project keeps, if the metric has it.
fn attribute_cap(name: &str, key: &str) -> Option<usize> {
    let is_request = name.starts_with("app.request.") || name.starts_with("browser.request.");
    Some(match (name, key) {
        (_, "screen" | "url.path") if !counts_users(name) => 200,
        (_, "network.type") if !counts_users(name) => 8,
        ("browser.web_vital.attribution", "target") => 200,
        ("browser.long_task.script_time", "script") => 100,
        (_, "host") if is_request => 50,
        _ if allowed(name, key).is_some() => 0,
        _ => return None,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn series_budget_is_per_metric_and_folds() {
        let mut guard = Guard::default();
        let res = Fields::new();
        let name = "browser.web_vital.attribution";
        let attrs = |t: usize, p: usize| -> Fields {
            [
                ("target".to_string(), format!("t{t}")),
                ("url.path".to_string(), format!("/a{p}")),
            ]
            .into()
        };
        for t in 0..100 {
            for p in 0..50 {
                assert!(guard.resolve(name, &res, &attrs(t, p), "", 1).is_some());
            }
        }
        let folded = guard.resolve(name, &res, &attrs(100, 0), "DE", 1).unwrap();
        assert_eq!(folded.get("target").map(String::as_str), Some("other"));
        assert_eq!(folded.get("url.path").map(String::as_str), Some("other"));
        assert_eq!(folded.get("country").map(String::as_str), Some("DE"));
        let other = guard
            .resolve("browser.long_task.duration", &res, &Fields::new(), "", 1)
            .unwrap();
        assert!(other.is_empty());
    }

    #[test]
    fn caps_survive_a_restart_and_reach_other_replicas() {
        let none = Fields::new();
        let release =
            |v: usize| -> Fields { [("service.version".into(), format!("1.{v}"))].into() };
        let mut first = Guard::default();
        for i in 0..50 {
            let tag = [("shelf".to_string(), i.to_string())].into();
            let name = format!("cart.size.{i}");
            assert!(first.resolve(&name, &release(i), &tag, "", 1).is_some());
        }
        let mut second = Guard::default();
        for (day, scope, value) in first.take_pending() {
            assert_eq!(day == 1, scope.starts_with("dim:"), "{scope}");
            second.merge(1, &scope, value);
        }
        assert!(first.take_pending().is_empty());
        assert!(
            second
                .resolve("cart.size.50", &none, &none, "", 1)
                .is_none()
        );
        assert!(
            second
                .resolve("cart.size.49", &none, &none, "", 1)
                .is_some()
        );
        let version = |guard: &mut Guard, v, day| {
            let dims = guard
                .resolve("app.crash", &release(v), &none, "", day)
                .unwrap();
            dims["service.version"].clone()
        };
        assert_eq!(version(&mut second, 7, 1), "1.7");
        assert_eq!(version(&mut second, 50, 1), "other");
        assert_eq!(version(&mut second, 50, 2), "1.50");

        let stored: Vec<Fields> = (0..2 * SERIES_BUDGET)
            .map(|i| [("url.path".into(), format!("/p{i}"))].into())
            .collect();
        second.count(2, "browser.page_view".into(), &stored);
        let page = [("url.path".to_string(), "/new".to_string())].into();
        assert!(
            second
                .resolve("browser.page_view", &none, &page, "", 2)
                .is_none()
        );
        assert!(
            second
                .resolve("browser.page_view", &none, &stored[3], "", 2)
                .is_some()
        );
    }

    #[test]
    fn a_path_is_short_and_names_nobody() {
        let long = format!("/{}", "a".repeat(62));
        assert_eq!(path(&format!("{long}é")), long);
        assert_eq!(path("/a/b?x=1"), "/a/b");
        assert_eq!(path("/users/:id?/posts?page=2"), "/users/:id?/posts");
        assert_eq!(path("/orders/1234#top"), "/orders/:id");
        assert_eq!(path("/a/b/c/d/e/f/g"), "/a/b/c/d/e/f/*");
    }
}
