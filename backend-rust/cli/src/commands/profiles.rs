use super::Context;
use crate::{
    answers,
    api::Api,
    edition::Edition,
    error::{Failure, Kind, Result},
    profiles::{Config, Files, State},
};
use serde_json::json;
use std::collections::BTreeSet;

#[derive(clap::Subcommand)]
pub enum Command {
    /// List configured profiles
    List,
    /// Set the current profile
    Use {
        /// Profile name, from "profiles list"
        #[arg(value_name = "PROFILE")]
        id: String,
    },
}

#[derive(clap::Subcommand)]
pub enum Projects {
    /// List projects visible to the authenticated user
    List,
    /// Set the current project for the active profile
    Use {
        /// Project ID, from "projects list"
        #[arg(value_name = "PROJECT_ID")]
        id: String,
    },
}

impl Failure {
    /// The commands about the profiles say with the exit code alone that a file is unusable.
    pub fn silent(self) -> Self {
        match self.kind {
            Kind::Internal => Self {
                kind: Kind::Silent(2),
                ..self
            },
            _ => self,
        }
    }
}

/// Both files, for a command that changes them.
pub struct Store {
    files: Files,
    pub config: Config,
    pub state: State,
}

impl Store {
    pub fn open(edition: Edition) -> Result<Self> {
        let files = Files::of(edition).map_err(|e| Failure::silent(crate::error::io_error(e)))?;
        Ok(Self {
            config: files.config().map_err(Failure::silent)?,
            state: files.state().map_err(Failure::silent)?,
            files,
        })
    }

    pub fn save(&self) -> Result<()> {
        let config = self.files.save_config(&self.config);
        let saved = config.and_then(|()| self.files.save_state(&self.state));
        saved.map_err(Failure::silent)
    }

    pub fn contains(&self, name: &str) -> bool {
        self.config.profiles.contains_key(name) || self.state.profiles.contains_key(name)
    }
}

pub fn unknown(name: &str) -> Failure {
    Failure::new(Kind::NoProfile, format!("there is no profile {name:?}"))
}

impl Command {
    pub fn run(&self, context: &Context) -> Result {
        let mut store = Store::open(context.edition)?;
        match self {
            Self::List => {
                let profiles = &store.config.profiles;
                let names: BTreeSet<_> =
                    profiles.keys().chain(store.state.profiles.keys()).collect();
                let current = &store.state.current_profile;
                let rows = names.into_iter().map(|name| {
                    let profile = profiles.get(name);
                    json!({
                        "name": name,
                        "url": profile.map_or("", |profile| &profile.url),
                        "username": profile.map_or("", |profile| &profile.username),
                        "current": name == current,
                    })
                });
                let rows: Vec<_> = rows.collect();
                // Without any profile, scripts know this list as null.
                let data = (!rows.is_empty()).then_some(rows);
                Ok(json!({"current": current, "data": data}))
            }
            Self::Use { id } => {
                if !store.contains(id) {
                    return Err(unknown(id));
                }
                store.state.current_profile.clone_from(id);
                store.save()?;
                Ok(json!(format!("Now using profile {id:?}")))
            }
        }
    }
}

impl Projects {
    pub fn run(&self, context: &Context) -> Result {
        match self {
            Self::List => {
                let mut session = context.session().map_err(Failure::silent)?;
                if session.url().is_empty() {
                    let message = format!("profile {:?} has no URL", session.profile());
                    return Err(Failure::new(Kind::NotAuthenticated, message));
                }
                let mut projects = session.get("projects", &[])?;
                answers::projects(&mut projects, &["id", "name", "role", "organizationId"]);
                Ok(projects)
            }
            Self::Use { id } => {
                let files = Files::of(context.edition)
                    .map_err(|e| Failure::silent(crate::error::io_error(e)))?;
                let mut state = files.state().map_err(Failure::silent)?;
                let name = state.choose(context.args.profile.as_deref());
                let login = state.profiles.entry(name.clone()).or_default();
                login.current_project_id.clone_from(id);
                files.save_state(&state).map_err(Failure::silent)?;
                Ok(json!(format!(
                    "Now using project {id:?} for profile {name:?}"
                )))
            }
        }
    }
}
