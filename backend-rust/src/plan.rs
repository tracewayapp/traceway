use serde_json::{Value, json};
use std::collections::{HashMap, HashSet};
use std::path::{Component, Path, PathBuf};

pub fn field<'a>(p: &'a Value, k: &str) -> &'a str {
    p[k].as_str().unwrap_or_default()
}
pub fn url_key(p: &Value) -> String {
    let key = field(p, "envVar");
    if let Some(s) = p["urlEnvVar"].as_str().filter(|s| !s.is_empty()) {
        s.into()
    } else if let Some(s) = key.strip_suffix("TOKEN") {
        format!("{s}URL")
    } else if let Some(s) = key.strip_suffix("token") {
        format!("{s}url")
    } else if key.contains('.') {
        format!("{key}.url")
    } else {
        format!("{key}_URL")
    }
}
pub fn upload_file(p: &Value) -> &str {
    let file = field(p, "uploadTokenEnvFile");
    if file.is_empty() && !field(p, "uploadTokenEnvVar").is_empty() {
        field(p, "envFile")
    } else {
        file
    }
}
pub fn upload_key(p: &Value) -> &str {
    let k = field(p, "uploadTokenEnvVar");
    if !k.is_empty() {
        k
    } else if matches!(
        field(p, "framework"),
        "react" | "svelte" | "vuejs" | "jquery" | "nextjs"
    ) {
        "TRACEWAY_SOURCEMAP_TOKEN"
    } else {
        "TRACEWAY_UPLOAD_TOKEN"
    }
}
pub fn upload_url(p: &Value) -> String {
    if upload_file(p).to_lowercase().ends_with(".properties") && field(p, "envVar").contains('.') {
        url_key(p)
    } else {
        "TRACEWAY_URL".into()
    }
}
fn valid(key: &str, file: &str) -> bool {
    let prop = file.to_lowercase().ends_with(".properties");
    key.is_empty()
        || (!key.as_bytes()[0].is_ascii_digit()
            && key.len() <= 100
            && key.split('.').enumerate().all(|(i, part)| {
                (i == 0 || prop)
                    && !part.is_empty()
                    && part.bytes().all(|c| c.is_ascii_alphanumeric() || c == b'_')
            }))
}
fn clean(path: &Path) -> PathBuf {
    let mut out = PathBuf::new();
    for c in path.components() {
        match c {
            Component::CurDir => {}
            Component::ParentDir if out.file_name().is_some() => {
                out.pop();
            }
            _ => out.push(c),
        }
    }
    out
}
pub fn validate(input: &Value, base: &Path) -> Result<Value, String> {
    let projects = input["projects"]
        .as_array()
        .filter(|v| !v.is_empty())
        .ok_or("At least one project is required")?;
    if projects.len() > 20 {
        return Err("At most 20 projects per plan".into());
    }
    let mut slots = HashMap::new();
    let mut names = HashSet::new();
    let mut canonical = vec![];
    for p in projects {
        let name = field(p, "name").trim();
        if name.is_empty()
            || name.chars().count() > 100
            || !name.chars().all(|c| {
                c.is_ascii_alphanumeric() || c.is_ascii_whitespace() || matches!(c, '-' | '_')
            })
        {
            return Err("Invalid project name".into());
        }
        if !names.insert(name) {
            return Err(format!("Duplicate project name in plan: {name}"));
        }
        if field(p, "framework").is_empty() {
            return Err(format!("Missing framework for {name}"));
        }
        let mut v = json!({"name":name,"framework":p["framework"]});
        for k in [
            "envFile",
            "envVar",
            "urlEnvVar",
            "envFormat",
            "uploadTokenEnvFile",
            "uploadTokenEnvVar",
        ] {
            if !p[k].is_null() && !p[k].is_string() {
                return Err(format!("Invalid {k}"));
            }
            if !field(p, k).is_empty() {
                v[k] = p[k].clone()
            }
        }
        let file = field(p, "envFile");
        let key = field(p, "envVar");
        let upload = upload_file(p);
        if file.chars().count() > 300 || upload.chars().count() > 300 {
            return Err("envFile must be 300 characters or fewer".into());
        }
        if !file.is_empty() && key.is_empty() {
            return Err("envFile requires envVar".into());
        }
        if upload.is_empty() && !field(p, "uploadTokenEnvVar").is_empty() {
            return Err("uploadTokenEnvVar requires an uploadTokenEnvFile or envFile".into());
        }
        for (k, f) in [
            ("envVar", file),
            ("urlEnvVar", file),
            ("uploadTokenEnvVar", upload),
        ] {
            if !valid(field(p, k), f) {
                return Err(format!("{k} must be a valid environment variable name"));
            }
        }
        if [
            "VITE_",
            "NEXT_PUBLIC_",
            "PUBLIC_",
            "REACT_APP_",
            "EXPO_PUBLIC_",
            "NUXT_PUBLIC_",
            "VUE_APP_",
            "GATSBY_",
        ]
        .iter()
        .any(|prefix| upload_key(p).to_uppercase().starts_with(prefix))
        {
            return Err("uploadTokenEnvVar must not have a public prefix such as VITE_ or NEXT_PUBLIC_: the upload token is a secret".into());
        }
        let format = field(p, "envFormat");
        if !matches!(format, "" | "token" | "connectionString") {
            return Err("Invalid envFormat".into());
        }
        if format != "connectionString" && !key.is_empty() && key == url_key(p) {
            return Err("urlEnvVar must differ from envVar".into());
        }
        let mut slot = |file: &str, k: &str, url: bool| -> Result<(), String> {
            let pair = (clean(&base.join(file)), k.to_string());
            if let Some(other) = slots.insert(pair, url)
                && !(url && other)
            {
                return Err(format!(
                    "Conflicting environment variable assignments in {file}: {k}"
                ));
            }
            Ok(())
        };
        if !file.is_empty() {
            slot(file, key, false)?;
            if format != "connectionString" {
                slot(file, &url_key(p), true)?
            }
        }
        if !upload.is_empty() {
            slot(upload, upload_key(p), false)?;
            slot(upload, &upload_url(p), true)?
        }
        if let Some(d) = p.get("deployment").filter(|d| !d.is_null()) {
            for (k, max) in [("platform", 100), ("instructions", 2000)] {
                let s = field(d, k).trim();
                if s.chars().count() > max {
                    return Err(format!("deployment {k} must be {max} characters or fewer"));
                }
                v["deployment"][k] = json!(s)
            }
        }
        canonical.push(Value::Object(
            [
                "name",
                "framework",
                "envFile",
                "envVar",
                "envFormat",
                "urlEnvVar",
                "uploadTokenEnvFile",
                "uploadTokenEnvVar",
                "deployment",
            ]
            .into_iter()
            .filter_map(|k| Some((k.to_string(), v.get(k)?.clone())))
            .collect(),
        ));
    }
    Ok(json!({"projects":canonical}))
}
