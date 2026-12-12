use super::*;
use regex::Regex;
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
            path.truncate(path.floor_char_boundary(64));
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
    series: HashSet<(String, Fields)>,
    globals: HashSet<String>,
    custom: HashMap<String, HashSet<String>>,
}
fn admit(set: &mut HashSet<String>, value: &str, cap: usize) -> bool {
    set.contains(value) || set.len() < cap && set.insert(value.into())
}
impl Guard {
    pub fn resolve(
        &mut self,
        name: &str,
        res: &Fields,
        attrs: &Fields,
        day: i64,
    ) -> Option<Fields> {
        static CUSTOM: LazyLock<Regex> =
            LazyLock::new(|| Regex::new(r"^[a-z][a-z0-9_.]{0,62}$").unwrap());
        static GLOBAL: LazyLock<Regex> =
            LazyLock::new(|| Regex::new(r"^custom\.[a-z][a-z0-9_]{0,31}$").unwrap());
        if self.day != day {
            self.day = day;
            self.series.clear();
            self.values.clear();
        }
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
        }
        let mut out = Fields::new();
        let mut set = |k: &str, v: &str, cap: usize, custom: bool| {
            if v.is_empty() {
                return;
            }
            let scope = if custom {
                format!("{name}:{k}")
            } else {
                k.to_owned()
            };
            let value = if k == "url.path" && !custom {
                path(v)
            } else {
                v.to_owned()
            };
            let accepted = value.len() <= 64
                && if let Some(list) = allowed(name, k) {
                    list.split_whitespace().any(|s| s == value)
                } else {
                    admit(self.values.entry(scope).or_default(), &value, cap)
                };
            out.insert(k.into(), if accepted { value } else { "other".into() });
        };
        for (k, v) in res {
            if let Some(cap) = resource_cap(k) {
                set(k, v, cap, false)
            } else if GLOBAL.is_match(k) && admit(&mut self.globals, k, 2) {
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
                if k.len() <= 64 && admit(self.custom.get_mut(name)?, k, 2) {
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
        for k in ["target", "script", "url.path", "screen", "host", ""] {
            let key = (name.to_owned(), out.clone());
            if self.series.contains(&key) || self.series.len() < 5000 && self.series.insert(key) {
                return Some(out);
            }
            if let Some(v) = out.get_mut(k) {
                *v = "other".into()
            }
        }
        None
    }
}
