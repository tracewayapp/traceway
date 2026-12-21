use super::*;
use regex::Regex;
use std::cell::RefCell;
use std::hash::BuildHasher;
use std::sync::LazyLock;

pub fn catalog(name: &str) -> Option<(&'static str, f64)> {
    Some(match name {
        "browser.web_vital.lcp"
        | "browser.web_vital.fcp"
        | "browser.web_vital.ttfb"
        | "app.start.duration"
        | "app.screen.ttid"
        | "app.screen.ttfd" => ("ms", 120000.),
        "browser.web_vital.inp"
        | "browser.view.inp"
        | "browser.long_task.duration"
        | "browser.long_task.script_time"
        | "browser.route_timing.duration" => ("ms", 60000.),
        "browser.web_vital.cls" | "browser.view.cls" => ("", 10.),
        "browser.long_task.blocking_time" | "app.hang.duration" => ("ms", 600000.),
        "browser.page_load.duration"
        | "browser.page_load.dom_content_loaded"
        | "browser.request.duration"
        | "app.request.duration" => ("ms", 300000.),
        "browser.page.transfer_size" => ("By", 1073741824.),
        "app.request.bytes" => ("By", 4294967296.),
        "app.memory.peak" | "app.size" => ("By", 68719476736.),
        "app.disk.used" => ("By", 1099511627776.),
        "app.cpu.time" => ("ms", 86400000.),
        "app.energy" => ("", 1e9),
        "app.frames.slow"
        | "app.frames.slow.total"
        | "app.frames.frozen"
        | "app.frames.frozen.total"
        | "app.hang"
        | "app.crash"
        | "app.anr"
        | "app.oom"
        | "app.session"
        | "app.user"
        | "app.user.affected"
        | "app.request.failed"
        | "app.request.failed.total"
        | "browser.request.failed"
        | "browser.request.failed.total"
        | "browser.js_error"
        | "browser.rage_click"
        | "browser.page_view"
        | "browser.session"
        | "browser.web_vital.attribution"
        | "browser.user"
        | "browser.user.affected" => ("count", 0.),
        _ => return None,
    })
}

/// Whether the catalog lists the metric as a distribution.
pub fn distribution(name: &str) -> bool {
    catalog(name).is_some_and(|(_, max)| max > 0.)
}

/// The value up to which a rated metric is good.
pub fn good(name: &str) -> Option<f64> {
    Some(match name {
        "browser.web_vital.lcp" => 2500.,
        "browser.web_vital.fcp" => 1800.,
        "browser.web_vital.ttfb" => 800.,
        "browser.web_vital.inp" | "browser.view.inp" | "browser.long_task.blocking_time" => 200.,
        "browser.web_vital.cls" | "browser.view.cls" => 0.1,
        _ => return None,
    })
}

fn path(raw: &str) -> String {
    static IDENTIFIER: LazyLock<Regex> = LazyLock::new(|| {
        Regex::new(r"(?i)^[0-9]+$|^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$|%[0-7][0-9a-f]").unwrap()
    });
    static TOKEN: LazyLock<Regex> =
        LazyLock::new(|| Regex::new(r"(?i)^[0-9a-f]{8,}$|^[a-z0-9_=.~\-]{20,}$").unwrap());
    let mut end = raw.len();
    for (i, c) in raw.char_indices() {
        if c == '#'
            || c == '?'
                && !(raw[..i].rsplit('/').next().unwrap().starts_with(':')
                    && raw[i + 1..].starts_with('/'))
        {
            end = i;
            break;
        }
    }
    let mut parts: Vec<_> = raw[..end]
        .split('/')
        .filter(|v| !v.is_empty())
        .take(7)
        .map(|v| {
            if IDENTIFIER.is_match(v) || v.bytes().any(|b| b.is_ascii_digit()) && TOKEN.is_match(v)
            {
                ":id"
            } else {
                v
            }
        })
        .collect();
    let mut more = parts.len() > 6;
    parts.truncate(6);
    loop {
        let mut path = format!("/{}{}", parts.join("/"), if more { "/*" } else { "" });
        if parts.len() <= 1 || path.len() <= 64 {
            // Go cuts at byte 64; each byte of a split character is then stored as U+FFFD.
            if path.len() > 64 {
                let cut = path.floor_char_boundary(64);
                path.truncate(cut);
                path.extend(std::iter::repeat_n('\u{FFFD}', 64 - cut));
            }
            return path;
        }
        more = true;
        parts.pop();
    }
}

fn resource_cap(k: &str) -> Option<usize> {
    Some(match k {
        "service.version" => 50,
        "deployment.environment.name" | "os.name" => 10,
        "os.major" => 30,
        "browser.name" | "server_name" => 20,
        "browser.major" => 60,
        "browser.mobile" | "device.form_factor" | "device.class" => 0,
        _ => return None,
    })
}
fn allowed(name: &str, key: &str) -> Option<&'static str> {
    Some(match (name, key) {
        (_, "browser.mobile") => "true false",
        (_, "device.form_factor") => "phone tablet desktop",
        (_, "device.class") => "low mid high",
        ("browser.web_vital.attribution", "rating") => "needs-improvement poor",
        ("browser.web_vital.attribution", "vital") => "lcp inp cls",
        ("browser.web_vital.attribution", "phase") => "input_delay processing presentation",
        (n, "rating") if n.starts_with("browser.web_vital.") || n.starts_with("browser.view.") => {
            "good needs-improvement poor"
        }
        (n, "navigation_type")
            if n.starts_with("browser.web_vital.") && n != "browser.web_vital.attribution" =>
        {
            "navigate reload back-forward back-forward-cache prerender restore"
        }
        ("browser.view.inp" | "browser.view.cls", "view_type") => "load soft",
        ("browser.route_timing.duration", "outcome") => "settled timeout interrupted",
        ("browser.route_timing.duration", "type") => "push replace traverse",
        ("browser.long_task.duration", "type") => "long-animation-frame longtask",
        ("browser.user.affected", "issue") => {
            "js_error poor_lcp poor_inp poor_cls rage_click failed_request"
        }
        ("app.user.affected", "issue") => {
            "crash anr hang oom slow_start frozen_frames failed_request"
        }
        ("app.start.duration", "start_type") => "cold warm hot",
        _ => return None,
    })
}
#[derive(Default)]
pub(super) struct Guard {
    day: i64,
    values: HashMap<String, HashSet<String>>,
    series: HashMap<String, HashSet<u64>>,
    globals: HashSet<String>,
    custom: HashMap<String, HashSet<String>>,
    pending: Vec<Entry>,
}
/// What a guard admitted, as replicas share it and a restart reads it back: the day, or 0 for a
/// registration that outlives it, the scope and the value.
pub(super) type Entry = (i64, String, String);
fn admit(set: &mut HashSet<String>, value: &str, cap: usize, fresh: impl FnOnce(String)) -> bool {
    if !set.contains(value) {
        if set.len() >= cap {
            return false;
        }
        set.insert(value.into());
        fresh(value.into())
    }
    true
}
fn hash(dims: &Fields) -> u64 {
    std::hash::BuildHasherDefault::<std::hash::DefaultHasher>::default().hash_one(dims)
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
        series.extend(stored.iter().map(hash))
    }
    pub fn resolve(
        &mut self,
        name: &str,
        res: &Fields,
        attrs: &Fields,
        country: &str,
        day: i64,
    ) -> Option<Fields> {
        static CUSTOM: LazyLock<Regex> =
            LazyLock::new(|| Regex::new(r"^[a-z][a-z0-9_.]{0,62}$").unwrap());
        static GLOBAL: LazyLock<Regex> =
            LazyLock::new(|| Regex::new(r"^custom\.[a-z][a-z0-9_]{0,31}$").unwrap());
        self.roll(day);
        let fresh = RefCell::new(vec![]);
        let custom = catalog(name).is_none();
        if custom && !self.custom.contains_key(name) {
            if self.custom.len() >= 50
                || !CUSTOM.is_match(name)
                || ["browser.", "app.", "custom.", "traceway."]
                    .iter()
                    .any(|s| name.starts_with(s))
            {
                return None;
            }
            self.custom.insert(name.into(), HashSet::new());
            fresh.borrow_mut().push((0, "metric".into(), name.into()));
        }
        let mut out = Fields::new();
        let mut set = |k: &str, v: &str, cap: usize, custom: bool| {
            if v.is_empty() {
                return;
            }
            let scope = if custom {
                format!("{name}/{k}")
            } else {
                k.to_owned()
            };
            let normalized = k == "url.path" && !custom;
            let value = if normalized { path(v) } else { v.to_owned() };
            let accepted = (normalized || value.len() <= 64)
                && if let Some(list) = allowed(name, k) {
                    list.split_whitespace().any(|s| s == value)
                } else {
                    let note = format!("dim:{scope}");
                    admit(self.values.entry(scope).or_default(), &value, cap, |v| {
                        fresh.borrow_mut().push((day, note, v))
                    })
                };
            out.insert(k.into(), if accepted { value } else { "other".into() });
        };
        for (k, v) in res {
            if let Some(cap) = resource_cap(k) {
                set(k, v, cap, false)
            } else if GLOBAL.is_match(k)
                && admit(&mut self.globals, k, 2, |k| {
                    fresh.borrow_mut().push((0, "global_key".into(), k))
                })
            {
                set(k, v, 50, false)
            }
        }
        if let Some(service) = res.get("service.name") {
            set("server_name", service, 20, false)
        }
        let per_user = name.starts_with("app.user") || name.starts_with("browser.user");
        for (k, v) in attrs {
            if resource_cap(k).is_some() || k == "country" || k.starts_with("custom.") {
                continue;
            }
            if custom {
                let keys = self.custom.get_mut(name)?;
                if k.len() <= 64
                    && admit(keys, k, 2, |k| {
                        fresh
                            .borrow_mut()
                            .push((0, format!("metric_key:{name}"), k))
                    })
                {
                    set(k, v, 50, true)
                }
                continue;
            }
            let cap = match (name, k.as_str()) {
                (_, "screen" | "url.path") if !per_user => 200,
                (_, "network.type") if !per_user => 8,
                ("browser.web_vital.attribution", "target") => 200,
                ("browser.long_task.script_time", "script") => 100,
                (n, "host")
                    if n.starts_with("app.request.") || n.starts_with("browser.request.") =>
                {
                    50
                }
                _ if allowed(name, k).is_some() => 0,
                _ => continue,
            };
            set(k, v, cap, false)
        }
        if !country.is_empty() {
            out.insert("country".into(), country.into());
        }
        // Bounds what waits while the main DB is down.
        if self.pending.len() < 4096 {
            self.pending.append(&mut fresh.into_inner())
        }
        // Over the budget a new series loses its widest dimensions first; folded series get room of their own,
        // up to twice the budget per metric.
        let series = self.series.entry(name.to_owned()).or_default();
        let used = series.len();
        if !series.contains(&hash(&out)) && used >= SERIES_BUDGET {
            for k in ["target", "script", "url.path", "screen", "host"] {
                match out.get_mut(k) {
                    Some(v) if v != "other" => *v = "other".into(),
                    _ => continue,
                }
                if series.contains(&hash(&out)) {
                    break;
                }
            }
            if !series.contains(&hash(&out)) && used >= 2 * SERIES_BUDGET {
                return None;
            }
        }
        series.insert(hash(&out));
        Some(out)
    }
}
pub(super) const SERIES_BUDGET: usize = 5000;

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
            second.merge(1, &scope, value)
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
    fn long_paths_cut_like_go() {
        let cut = path(&format!("/{}é", "a".repeat(62)));
        assert_eq!(cut, format!("/{}\u{FFFD}", "a".repeat(62)));
        assert_eq!(path("/a/b?x=1"), "/a/b");
    }
}
