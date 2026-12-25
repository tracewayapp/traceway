//! Remote configuration of the browser and app SDKs: rules and captures decide what each client
//! records and uploads, and clients poll for the outcome over OpAMP.

pub mod conditions;
pub mod evaluate;
mod matcher;
pub mod progress;
pub mod reasons;
pub mod settings;

use std::env;

pub use conditions::compare_versions;

use crate::{
    Connection,
    error::{Result, err},
    repositories::transactional::projects,
};

/// How often clients poll, in seconds.
pub fn heartbeat() -> u64 {
    env::var("OPAMP_POLL_INTERVAL_SECONDS")
        .ok()
        .and_then(|seconds| seconds.parse::<i64>().ok())
        .unwrap_or(300)
        .clamp(60, 86400) as u64
}

/// The projects instrumented by a browser or app SDK.
pub fn is_client(framework: &str) -> bool {
    matches!(
        framework,
        "react" | "svelte" | "vuejs" | "jquery" | "react-native" | "flutter" | "android" | "ios"
    )
}

/// Refuses a project whose SDK does not poll for its configuration.
pub fn check(db: &Connection, project: &str) -> Result<()> {
    let framework = projects::framework(db, project)?;
    if !is_client(&framework) {
        return Err(err(
            403,
            "Remote SDK configuration is only available for browser, Flutter, iOS, Android and React Native projects",
        ));
    }
    Ok(())
}
