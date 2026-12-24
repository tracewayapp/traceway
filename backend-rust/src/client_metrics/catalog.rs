//! The metrics that browsers and apps report, and what is known about them.

/// The unit of a listed metric and the largest value of its distribution, which is 0 for a counter.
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

/// How many values of a resource's dimension a project keeps. Those with 0 have a fixed list.
pub(super) fn resource_cap(k: &str) -> Option<usize> {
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

/// The values a dimension can have, where they are known.
pub(super) fn allowed(name: &str, key: &str) -> Option<&'static str> {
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
