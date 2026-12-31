//! A profile that is logged in.
use crate::{
    api::{self, Api, Body, Instance, Method, Query},
    edition::Edition,
    error::{Failure, Kind, Result, io_error},
    profiles::{DEVICE, Files, Login, State},
};
use chrono::Utc;
use serde::Deserialize;
use serde_json::json;

pub struct Session {
    edition: Edition,
    files: Files,
    name: String,
    instance: Instance,
    login: Login,
}

#[derive(Default, Deserialize)]
#[serde(default)]
pub struct Tokens {
    pub access_token: String,
    pub refresh_token: String,
    /// In seconds, 0 for a token that does not expire.
    pub expires_in: i64,
}

impl Tokens {
    /// A token that nothing renews.
    pub fn access(token: String) -> Self {
        Self {
            access_token: token,
            ..Self::default()
        }
    }

    pub fn store(&self, login: &mut Login) {
        login.jwt.clone_from(&self.access_token);
        if !self.refresh_token.is_empty() {
            login.refresh_token.clone_from(&self.refresh_token);
        }
        login.token_expires_at = match self.expires_in {
            ..=0 => 0,
            seconds => Utc::now().timestamp() + seconds,
        };
    }
}

impl Session {
    pub fn open(edition: Edition, profile: Option<&str>) -> Result<Self> {
        let files = Files::of(edition).map_err(io_error)?;
        let (mut config, mut state) = (files.config()?, files.state()?);
        let name = state.choose(profile);
        let missing = |what| Failure::new(Kind::NotAuthenticated, format!("{what}: {name:?}"));
        let profile = config.profiles.remove(&name);
        let profile = profile.ok_or_else(|| missing("no profile configured"))?;
        let login = state.profiles.remove(&name).unwrap_or_default();
        if login.jwt.is_empty() {
            return Err(missing("the profile has no stored token"));
        }
        Ok(Self {
            edition,
            files,
            name,
            instance: Instance::new(&profile.url).map_err(io_error)?,
            login,
        })
    }

    pub fn url(&self) -> &str {
        self.instance.url()
    }

    pub fn profile(&self) -> &str {
        &self.name
    }

    /// The project selected with `projects use`, empty when none is.
    pub fn project(&self) -> &str {
        &self.login.current_project_id
    }

    fn renew(&mut self) -> Result<()> {
        if self.adopt() {
            return Ok(());
        }
        let request = json!({
            "grant_type": "refresh_token",
            "refresh_token": self.login.refresh_token,
        });
        let answer = match self.instance.post("auth/token", request) {
            // Lost the race: the winner may have saved its tokens by now.
            Err(e) if e.detail == "invalid_grant" && self.adopt() => return Ok(()),
            Err(e) if e.detail == "invalid_grant" => return Err(api::expired()),
            answer => answer?,
        };
        let tokens: Tokens = serde_json::from_value(answer).unwrap_or_default();
        if tokens.access_token.is_empty() {
            return Err(api::expired());
        }
        tokens.store(&mut self.login);
        if let Err(e) = self.save(&tokens) {
            eprintln!(
                "warning: refreshed access token but could not save it: {} (later commands may require '{} login' again)",
                e.message,
                self.edition.binary()
            );
        }
        Ok(())
    }

    /// Takes the tokens another process saved since. A refresh token works once and presenting a
    /// spent one revokes the login, so theirs are preferred to refreshing again.
    fn adopt(&mut self) -> bool {
        let saved = self.files.state().ok();
        let Some(saved) = saved.and_then(|mut state| state.profiles.remove(&self.name)) else {
            return false;
        };
        if saved.jwt.is_empty() || saved.jwt == self.login.jwt {
            return false;
        }
        if !saved.refresh_token.is_empty() {
            self.login.refresh_token = saved.refresh_token;
        }
        if saved.token_expires_at > 0 && saved.token_expires_at <= Utc::now().timestamp() {
            return false;
        }
        self.login.jwt = saved.jwt;
        self.login.token_expires_at = saved.token_expires_at;
        true
    }

    /// Reads the file again, so that a project chosen meanwhile stays.
    fn save(&self, tokens: &Tokens) -> Result<()> {
        let mut state: State = self.files.state()?;
        let login = state.profiles.entry(self.name.clone()).or_default();
        tokens.store(login);
        if login.credential_kind.is_empty() {
            login.credential_kind = DEVICE.into();
        }
        self.files.save_state(&state)
    }
}

impl Api for Session {
    fn send(&mut self, method: Method, path: &str, query: Query, body: Body) -> Result {
        let call = |session: &Self| {
            let token = &session.login.jwt;
            session
                .instance
                .send(token, method.clone(), path, query, &body)
        };
        let renewable =
            self.login.credential_kind == DEVICE && !self.login.refresh_token.is_empty();
        match call(self) {
            Err(e) if e.kind == Kind::TokenExpired && renewable => {
                self.renew()?;
                call(self)
            }
            answer => answer,
        }
    }
}
