//! The self-monitoring of `traceway-runner`: its tasks, errors and what the process uses.

use super::{exception, export, runtime, settings};
pub use super::{
    exception::capture,
    export::{enabled, stop},
    task::{Task, task},
};

/// Starts reporting under the runner's name.
pub fn start(connection: &str, name: &str) -> Result<(), String> {
    let (token, base) = settings::connection(connection)?;
    export::start(
        format!("{base}/api/otel/v1"),
        format!("Bearer {token}"),
        Some(name),
    );
    exception::install_panic_hook();
    runtime::start();
    Ok(())
}
