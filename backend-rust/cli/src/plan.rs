//! The plan of a setup: the projects to create and where their tokens go. The CLI and the server check it alike.
use serde_json::{Map, Value, json};
use std::{
    collections::{HashMap, HashSet},
    path::{Component, Path, PathBuf},
};

type Result<T, E = String> = std::result::Result<T, E>;

/// The keys of a project in the order they are kept.
const KEYS: [&str; 9] = [
    "name",
    "framework",
    "envFile",
    "envVar",
    "envFormat",
    "urlEnvVar",
    "uploadTokenEnvFile",
    "uploadTokenEnvVar",
    "deployment",
];

/// Bundlers put variables with these prefixes into the code that browsers download.
const PUBLIC_PREFIXES: [&str; 8] = [
    "VITE_",
    "NEXT_PUBLIC_",
    "PUBLIC_",
    "REACT_APP_",
    "EXPO_PUBLIC_",
    "NUXT_PUBLIC_",
    "VUE_APP_",
    "GATSBY_",
];

/// The text at a key, empty if there is none.
pub fn field<'a>(p: &'a Value, k: &str) -> &'a str {
    p[k].as_str().unwrap_or_default()
}

/// The variable the instance's URL goes into.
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

/// The file the source map upload token goes into.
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
    if is_properties(upload_file(p)) && field(p, "envVar").contains('.') {
        url_key(p)
    } else {
        "TRACEWAY_URL".into()
    }
}

fn is_properties(file: &str) -> bool {
    file.to_lowercase().ends_with(".properties")
}

/// Whether a key is a variable name. Only a .properties file can hold one with dots.
fn valid(key: &str, file: &str) -> bool {
    let prop = is_properties(file);
    key.is_empty()
        || (!key.as_bytes()[0].is_ascii_digit()
            && key.len() <= 100
            && key.split('.').enumerate().all(|(i, part)| {
                (i == 0 || prop)
                    && !part.is_empty()
                    && part.bytes().all(|c| c.is_ascii_alphanumeric() || c == b'_')
            }))
}

/// The path without `.` and `..`, so that one file has one spelling.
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

/// Checks a plan whose files are relative to `base`, and returns it with only the known keys.
pub fn validate(input: &Value, base: &Path) -> Result<Value> {
    let projects = input["projects"]
        .as_array()
        .filter(|projects| !projects.is_empty())
        .ok_or("At least one project is required")?;
    if projects.len() > 20 {
        return Err("At most 20 projects per plan".into());
    }
    let mut names = HashSet::new();
    let mut slots = Slots {
        base,
        taken: HashMap::new(),
    };
    let mut checked = vec![];
    for project in projects {
        let name = check_name(project)?;
        if !names.insert(name) {
            return Err(format!("Duplicate project name in plan: {name}"));
        }
        if field(project, "framework").is_empty() {
            return Err(format!("Missing framework for {name}"));
        }
        for key in &KEYS[2..8] {
            if !project[key].is_null() && !project[key].is_string() {
                return Err(format!("Invalid {key}"));
            }
        }
        check_variables(project)?;
        slots.assign(project)?;
        let deployment = check_deployment(project)?;
        checked.push(canonical(project, name, deployment));
    }
    Ok(json!({"projects": checked}))
}

fn check_name(project: &Value) -> Result<&str> {
    let name = field(project, "name").trim();
    let allowed =
        |c: char| c.is_ascii_alphanumeric() || c.is_ascii_whitespace() || matches!(c, '-' | '_');
    if name.is_empty() || name.chars().count() > 100 || !name.chars().all(allowed) {
        return Err("Invalid project name".into());
    }
    Ok(name)
}

fn check_variables(project: &Value) -> Result<()> {
    let file = field(project, "envFile");
    let key = field(project, "envVar");
    let upload = upload_file(project);
    if file.chars().count() > 300 || upload.chars().count() > 300 {
        return Err("envFile must be 300 characters or fewer".into());
    }
    for (label, candidate) in [("envFile", file), ("uploadTokenEnvFile", upload)] {
        if !candidate.is_empty() && !is_relative_workspace_path(candidate) {
            return Err(format!(
                "{label} must be a relative path inside the plan directory"
            ));
        }
    }
    if !file.is_empty() && key.is_empty() {
        return Err("envFile requires envVar".into());
    }
    if upload.is_empty() && !field(project, "uploadTokenEnvVar").is_empty() {
        return Err("uploadTokenEnvVar requires an uploadTokenEnvFile or envFile".into());
    }
    for (name, file) in [
        ("envVar", file),
        ("urlEnvVar", file),
        ("uploadTokenEnvVar", upload),
    ] {
        if !valid(field(project, name), file) {
            return Err(format!("{name} must be a valid environment variable name"));
        }
    }
    let upload_key = upload_key(project).to_uppercase();
    if PUBLIC_PREFIXES
        .iter()
        .any(|prefix| upload_key.starts_with(prefix))
    {
        return Err("uploadTokenEnvVar must not have a public prefix such as VITE_ or NEXT_PUBLIC_: the upload token is a secret".into());
    }
    let format = field(project, "envFormat");
    if !matches!(format, "" | "token" | "connectionString") {
        return Err("Invalid envFormat".into());
    }
    if format != "connectionString" && !key.is_empty() && key == url_key(project) {
        return Err("urlEnvVar must differ from envVar".into());
    }
    Ok(())
}

/// The variables the projects of a plan write, and whether each holds a URL.
struct Slots<'a> {
    base: &'a Path,
    taken: HashMap<(PathBuf, String), bool>,
}

impl Slots<'_> {
    fn assign(&mut self, project: &Value) -> Result<()> {
        let file = field(project, "envFile");
        if !file.is_empty() {
            self.take(file, field(project, "envVar"), false)?;
            if field(project, "envFormat") != "connectionString" {
                self.take(file, &url_key(project), true)?;
            }
        }
        let upload = upload_file(project);
        if !upload.is_empty() {
            self.take(upload, upload_key(project), false)?;
            self.take(upload, &upload_url(project), true)?;
        }
        Ok(())
    }

    /// Projects can share the variable of the URL, which is the same for all of them.
    fn take(&mut self, file: &str, key: &str, is_url: bool) -> Result<()> {
        let slot = (clean(&self.base.join(file)), key.to_owned());
        match self.taken.insert(slot, is_url) {
            Some(was_url) if !(is_url && was_url) => Err(format!(
                "Conflicting environment variable assignments in {file}: {key}"
            )),
            _ => Ok(()),
        }
    }
}

fn is_relative_workspace_path(path: &str) -> bool {
    if path.contains('\0') {
        return false;
    }
    let parsed = Path::new(path);
    !parsed.is_absolute()
        && !parsed.components().any(|c| {
            matches!(
                c,
                Component::ParentDir | Component::RootDir | Component::Prefix(_)
            )
        })
}

fn check_deployment(project: &Value) -> Result<Option<Value>> {
    let Some(deployment) = project.get("deployment").filter(|d| !d.is_null()) else {
        return Ok(None);
    };
    let mut checked = Map::new();
    for (key, max) in [("platform", 100), ("instructions", 2000)] {
        let text = field(deployment, key).trim();
        if text.chars().count() > max {
            return Err(format!(
                "deployment {key} must be {max} characters or fewer"
            ));
        }
        checked.insert(key.into(), text.into());
    }
    Ok(Some(checked.into()))
}

fn canonical(project: &Value, name: &str, deployment: Option<Value>) -> Value {
    let value = |key| match key {
        "name" => Some(name.into()),
        "framework" => Some(project[key].clone()),
        "deployment" => deployment.clone(),
        _ => (!field(project, key).is_empty()).then(|| project[key].clone()),
    };
    KEYS.into_iter()
        .filter_map(|key| Some((key.to_owned(), value(key)?)))
        .collect::<Map<_, _>>()
        .into()
}
