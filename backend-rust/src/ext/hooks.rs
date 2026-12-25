//! Runs what the extension registered. Without an extension every hook is absent and allows everything.
#[cfg(feature = "pgch")]
use super::MigrationSet;
use super::{
    Alert, AlertHook, Context, CreatedOrg, CreatedUser, Extensions, LimitError, LimitHook,
};
use crate::{
    Connection,
    app::App,
    error::{Error, Result, err, internal, validation},
    monitoring::{self, Exception},
    notifications::message::Message,
    unwind,
};
use axum::{extract::Request, response::Response};
use std::{
    net::IpAddr,
    sync::{
        Arc,
        atomic::{AtomicU64, Ordering},
    },
};

fn installed() -> Option<&'static Extensions> {
    super::INSTALLED.get()
}

pub fn ingest_slots_per_cpu() -> Option<usize> {
    installed()?.ingest_slots_per_cpu
}

pub fn monitored_route(method: &str, path: &str) -> Option<&'static str> {
    installed()?
        .monitored_routes
        .iter()
        .find(|(m, route)| *m == method && matches_route(route, path))
        .map(|(_, route)| *route)
}

fn matches_route(route: &str, path: &str) -> bool {
    let mut segments = path.split('/');
    route.split('/').all(|part| {
        segments
            .next()
            .is_some_and(|s| part == s || (part.starts_with(':') && !s.is_empty()))
    }) && segments.next().is_none()
}

#[cfg(feature = "pgch")]
pub fn async_insert_default() -> Option<bool> {
    installed()?.async_insert_default
}

#[cfg(feature = "pgch")]
pub fn async_insert_connections() -> Option<usize> {
    installed()?.async_insert_connections
}

#[cfg(feature = "pgch")]
pub fn pg_migrations() -> &'static [MigrationSet] {
    installed().map_or(&[], |e| e.pg_migrations.as_slice())
}

pub async fn handle_route(app: Arc<App>, ip: IpAddr, req: Request) -> Result<Response> {
    let Some(handler) = installed().and_then(|e| e.route.as_ref()) else {
        return Err(err(404, "Not found"));
    };
    handler(Context(app), ip, req).await
}

fn run_limit(hook: Option<&LimitHook>, tx: &Connection, id: i64) -> Result<()> {
    let Some(hook) = hook else {
        return Ok(());
    };
    match hook(tx, id) {
        Ok(()) => Ok(()),
        Err(LimitError::Exceeded(message)) => Err(validation(&message)),
        Err(LimitError::Internal(message)) => Err(internal(message)),
    }
}

pub fn limit_project(tx: &Connection, org_id: i64) -> Result<()> {
    run_limit(
        installed().and_then(|e| e.project_limit.as_ref()),
        tx,
        org_id,
    )
}

pub fn limit_member(tx: &Connection, org_id: i64) -> Result<()> {
    run_limit(
        installed().and_then(|e| e.member_limit.as_ref()),
        tx,
        org_id,
    )
}

pub fn limit_check(tx: &Connection, org_id: i64) -> Result<()> {
    run_limit(installed().and_then(|e| e.check_limit.as_ref()), tx, org_id)
}

pub fn limit_organization(tx: &Connection, user_id: i64) -> Result<()> {
    run_limit(
        installed().and_then(|e| e.organization_limit.as_ref()),
        tx,
        user_id,
    )
}

pub fn organization_created(
    tx: &Connection,
    org: CreatedOrg,
    user: CreatedUser,
    cookies: &str,
) -> Result<()> {
    let Some(ext) = installed() else {
        return Ok(());
    };
    for hook in &ext.post_registration {
        hook(tx, &org, &user, cookies)?;
    }
    Ok(())
}

pub fn alert_fired(
    tx: &Connection,
    project: &str,
    rule: i64,
    delivery: &str,
    message: &Message,
) -> Result<()> {
    let Some(ext) = installed() else {
        return Ok(());
    };
    if ext.alert.is_empty() || message.recovered {
        return Ok(());
    }
    let email = message.email.as_ref();
    let exception = email.and_then(|email| email.exception.as_ref());
    let alert = Alert {
        project_id: project.into(),
        rule_id: rule,
        delivery_id: delivery.into(),
        rule_type: message.rule_type.clone(),
        issue_hash: exception.map_or_else(String::new, |exception| exception.hash.clone()),
        subject: message.subject.clone(),
        body: message.body.clone(),
    };
    for hook in &ext.alert {
        run_alert_hook(tx, hook, &alert)?;
    }
    Ok(())
}

/// A failing hook undoes its own work and never the customer's alert: Postgres aborts the whole
/// transaction on a failed statement until it is rolled back to a savepoint. The number keeps a
/// hook that opens a savepoint of the same name from taking the rollback of its own failure.
fn run_alert_hook(tx: &Connection, hook: &AlertHook, alert: &Alert) -> Result<()> {
    static CALLS: AtomicU64 = AtomicU64::new(0);
    let call = CALLS.fetch_add(1, Ordering::Relaxed);
    let savepoint = format!("alert_hook_{call}");
    let run = |sql: &str| tx.execute(&format!("{sql} {savepoint}"), []).map(|_| ());
    run("SAVEPOINT")?;
    let failure = match unwind::tick(|| hook(tx, alert.clone())) {
        Some(Ok(())) => match run("RELEASE SAVEPOINT") {
            Ok(()) => return Ok(()),
            Err(e) => Exception::from(&Error::from(e)),
        },
        Some(Err(e)) => e.into(),
        None => Exception::from("alert hook panicked"),
    };
    monitoring::capture_error(
        &format!(
            "alert hook failed (delivery={}, rule={})",
            alert.delivery_id, alert.rule_id
        ),
        failure,
    );
    run("ROLLBACK TO SAVEPOINT")?;
    run("RELEASE SAVEPOINT")?;
    Ok(())
}

pub fn shut_down() {
    let Some(ext) = installed() else {
        return;
    };
    for hook in &ext.shutdown {
        let _ = unwind::tick(|| hook());
    }
}

#[cfg(test)]
mod tests {
    use super::matches_route;

    #[test]
    fn a_route_matches_whole_segments() {
        let billing = "/api/organizations/:organizationId/billing";
        assert!(matches_route(billing, "/api/organizations/7/billing"));
        assert!(matches_route(
            "/api/webhooks/stripe",
            "/api/webhooks/stripe"
        ));
        for path in [
            "/api/organizations//billing",
            "/api/organizations/7/billing/portal",
            "/api/organizations/7",
            "/api/organizations/7/x/billing",
        ] {
            assert!(!matches_route(billing, path), "{path}");
        }
    }
}
