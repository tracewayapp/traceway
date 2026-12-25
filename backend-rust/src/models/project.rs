//! Projects and who may do what in them.

use serde::Serialize;

use crate::{
    error::{Result, validation},
    models::organization::OrgRole,
};

/// The project of a request, as far as its sender may see it.
#[derive(Clone)]
pub struct Project {
    pub id: String,
    pub org: i64,
    pub readonly: bool,
}

/// The project a telemetry token belongs to.
#[derive(Clone)]
pub struct TokenProject {
    pub id: String,
    /// It uploads source maps or symbols.
    pub symbols: bool,
    /// A browser or mobile project.
    pub client: bool,
    pub org: Option<i64>,
}

/// What a project is instrumented with.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub struct Framework(&'static str);

impl Framework {
    const ALL: [&str; 24] = [
        "gin",
        "fiber",
        "chi",
        "fasthttp",
        "stdlib",
        "custom",
        "react",
        "svelte",
        "vuejs",
        "nextjs",
        "nestjs",
        "express",
        "remix",
        "jquery",
        "react-native",
        "hono",
        "cloudflare",
        "opentelemetry",
        "symfony",
        "laravel",
        "django",
        "flutter",
        "android",
        "ios",
    ];

    pub fn parse(name: &str) -> Result<Self> {
        match Self::ALL.into_iter().find(|known| *known == name) {
            Some(known) => Ok(Self(known)),
            None => Err(validation(&format!(
                "Framework must be one of: {}",
                Self::ALL.join(", ")
            ))),
        }
    }

    pub fn name(self) -> &'static str {
        self.0
    }

    /// Whether its builds upload source maps or debug symbols, for which a project has a token.
    pub fn uploads_symbols(self) -> bool {
        matches!(
            self.0,
            "react" | "svelte" | "vuejs" | "jquery" | "flutter" | "android" | "ios"
        )
    }
}

/// A project as its members see it.
#[derive(Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Details {
    pub id: String,
    pub name: String,
    pub token: String,
    pub framework: String,
    pub organization_id: i64,
    pub created_at: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub source_map_token: Option<String>,
    pub drop_healthy_healthchecks: bool,
    pub healthcheck_paths: Vec<String>,
    pub profile_label_allowlist: Vec<String>,
    pub ai_flagged_terms: Vec<String>,
    pub ai_flagged_languages: Vec<String>,
    pub backend_url: String,
    pub role: OrgRole,
}
