//! The files of the profiles: the instance of each in the config file, its login in the state file.
use crate::{
    edition::Edition,
    error::{Failure, Kind, Result},
};
use serde::{Deserialize, Serialize, de::DeserializeOwned};
use serde_json::{Map, Value};
use std::{
    collections::BTreeMap,
    env, fs, io,
    os::unix::fs::DirBuilderExt,
    path::{Path, PathBuf},
};

pub const DEFAULT: &str = "default";

#[derive(Default, Deserialize, Serialize)]
#[serde(default)]
pub struct Config {
    /// Only in the shape before there was a state file, like the token and project of a profile.
    #[serde(skip_serializing_if = "String::is_empty")]
    current_profile: String,
    pub profiles: BTreeMap<String, Profile>,
    #[serde(flatten)]
    other: Map<String, Value>,
}

#[derive(Default, Deserialize, Serialize)]
#[serde(default)]
pub struct Profile {
    pub url: String,
    pub username: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    jwt: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    current_project_id: String,
    #[serde(flatten)]
    other: Map<String, Value>,
}

#[derive(Default, Deserialize, Serialize)]
#[serde(default)]
pub struct State {
    pub current_profile: String,
    pub profiles: BTreeMap<String, Login>,
    #[serde(flatten)]
    other: Map<String, Value>,
}

#[derive(Default, Deserialize, Serialize)]
#[serde(default)]
pub struct Login {
    pub jwt: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub refresh_token: String,
    /// In Unix seconds.
    #[serde(skip_serializing_if = "is_zero")]
    pub token_expires_at: i64,
    /// [`DEVICE`] or [`TOKEN`].
    #[serde(skip_serializing_if = "String::is_empty")]
    pub credential_kind: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    pub current_project_id: String,
    #[serde(flatten)]
    other: Map<String, Value>,
}

/// A login whose access token is renewed with its refresh token.
pub const DEVICE: &str = "device";
/// A personal access token.
pub const TOKEN: &str = "pat";

fn is_zero(n: &i64) -> bool {
    *n == 0
}

impl State {
    /// The profile to use: the one asked for, else the current one.
    pub fn choose(&self, asked: Option<&str>) -> String {
        [asked.unwrap_or_default(), &self.current_profile]
            .into_iter()
            .find(|name| !name.is_empty())
            .unwrap_or(DEFAULT)
            .to_owned()
    }
}

/// Where the files of an edition are.
#[derive(Clone)]
pub struct Files {
    config: PathBuf,
    state: PathBuf,
}

impl Files {
    pub fn of(edition: Edition) -> io::Result<Self> {
        let home = env::var_os("HOME").filter(|value| !value.is_empty());
        let path = |variable: &str, default: &str, file: &str| -> io::Result<PathBuf> {
            let base = env::var_os(variable).filter(|value| !value.is_empty());
            let dir = match (base, &home) {
                (Some(dir), _) => PathBuf::from(dir),
                (None, Some(home)) => PathBuf::from(home).join(default),
                (None, None) => {
                    return Err(io::Error::new(
                        io::ErrorKind::NotFound,
                        format!("neither {variable} nor HOME is set"),
                    ));
                }
            };
            Ok(dir.join(edition.binary()).join(file))
        };
        Ok(Self {
            config: path("XDG_CONFIG_HOME", ".config", "config.json")?,
            state: path("XDG_STATE_HOME", ".local/state", "state.json")?,
        })
    }

    /// Reads the config. One of the shape before there was a state file is split into the two.
    pub fn config(&self) -> Result<Config> {
        let mut config: Config = load(&self.config)?;
        if let Some(state) = config.split() {
            self.save_state(&state)?;
            self.save_config(&config)?;
        }
        Ok(config)
    }

    pub fn state(&self) -> Result<State> {
        load(&self.state)
    }

    pub fn save_config(&self, config: &Config) -> Result<()> {
        save(&self.config, config)
    }

    pub fn save_state(&self, state: &State) -> Result<()> {
        save(&self.state, state)
    }
}

impl Config {
    /// Takes out what belongs in the state file, if there is any of it.
    fn split(&mut self) -> Option<State> {
        let mut state = State {
            current_profile: std::mem::take(&mut self.current_profile),
            ..State::default()
        };
        for (name, profile) in &mut self.profiles {
            let login = Login {
                jwt: std::mem::take(&mut profile.jwt),
                current_project_id: std::mem::take(&mut profile.current_project_id),
                ..Login::default()
            };
            if !login.jwt.is_empty() || !login.current_project_id.is_empty() {
                state.profiles.insert(name.clone(), login);
            }
        }
        let found = !state.current_profile.is_empty() || !state.profiles.is_empty();
        found.then_some(state)
    }
}

/// A file that is not there is one without profiles.
fn load<T: DeserializeOwned + Default>(path: &Path) -> Result<T> {
    let failed = |e: &dyn std::fmt::Display| {
        Failure::new(Kind::Internal, format!("reading {}: {e}", path.display())).without_hint()
    };
    match fs::read(path) {
        Ok(json) => serde_json::from_slice(&json).map_err(|e| failed(&e)),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(T::default()),
        Err(e) => Err(failed(&e)),
    }
}

/// Replaces the file in one step, readable by its owner alone.
fn save(path: &Path, data: &impl Serialize) -> Result<()> {
    let write = || -> io::Result<()> {
        let folder = path.parent().unwrap_or(Path::new("."));
        fs::DirBuilder::new()
            .recursive(true)
            .mode(0o700)
            .create(folder)?;
        let mut file = tempfile::NamedTempFile::new_in(folder)?;
        serde_json::to_writer_pretty(&mut file, data)?;
        file.as_file().sync_all()?;
        file.persist(path)?;
        Ok(())
    };
    write().map_err(|e| {
        let message = format!("saving {}: {e}", path.display());
        Failure::new(Kind::Internal, message).without_hint()
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn keeps_every_key_of_a_file() {
        let state = json!({
            "current_profile": "a",
            "profiles": {"a": {"jwt": "x", "refresh_token": "y", "token_expires_at": 5,
                "credential_kind": "device", "current_project_id": "p", "later": [1]}},
            "later": {"b": null},
        });
        let read: State = serde_json::from_value(state.clone()).unwrap();
        assert_eq!(serde_json::to_string(&read).unwrap(), state.to_string());
    }

    #[test]
    fn splits_the_old_shape() {
        let mut config: Config = serde_json::from_value(json!({
            "current_profile": "a",
            "profiles": {
                "a": {"url": "http://a", "username": "u", "jwt": "x", "current_project_id": "p"},
                "b": {"url": "http://b"},
            },
        }))
        .unwrap();
        let state = config.split().unwrap();
        assert_eq!(
            serde_json::to_value(&state).unwrap(),
            json!({"current_profile": "a", "profiles": {"a": {"jwt": "x", "current_project_id": "p"}}})
        );
        assert_eq!(
            serde_json::to_value(&config).unwrap(),
            json!({"profiles": {"a": {"url": "http://a", "username": "u"},
                "b": {"url": "http://b", "username": ""}}})
        );
        assert!(config.split().is_none());
    }
}
