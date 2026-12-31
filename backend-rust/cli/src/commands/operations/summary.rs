//! What a change is about to do, for the person who confirms it.
use super::{Operation, Request, Scope};
use serde_json::Value;

impl Request<'_> {
    pub fn summary(&self) -> String {
        let id = self.id;
        let (resource, action) = (self.operation.resource, self.operation.action);
        match (resource, action) {
            ("monitors", "run") => return format!("About to queue a run of monitor {id}."),
            ("alerts", "enable" | "disable") => {
                return format!("About to {action} alert rule {id}.");
            }
            ("alerts", "snooze") if self.minutes == 0 => {
                return format!("About to clear the snooze on alert rule {id}.");
            }
            ("alerts", "snooze") => {
                return format!(
                    "About to snooze alert rule {id} for {} minutes.",
                    self.minutes
                );
            }
            _ => {}
        }
        let mut text = format!("About to {action} {resource}");
        if self.operation.has_id() {
            text += &format!(" {id}");
        }
        match self.operation.scope {
            Scope::Organization => text += &format!(" in organization {}", self.organization),
            Scope::User => text += " for your own account",
            Scope::Project => {}
        }
        if matches!(
            action,
            "update" | "replace" | "set-members" | "set-projects"
        ) {
            text += "; this replaces the submitted configuration";
        }
        text += match (resource, action) {
            ("slos", "update") => {
                "; changing sliKind, sliConfig or bucketMinutes resets the SLO's history and error budget"
            }
            ("slos", "delete") => "; the alert rules that reference it are permanently deleted too",
            ("monitors", "delete") => {
                "; it disappears from status pages, its queued and claimed run records and incidents are deleted, and its open monitor-down pages are resolved"
            }
            ("channels", "delete") => {
                "; ALL attached notification rules are permanently deleted too"
            }
            ("status-pages", "delete") => {
                "; this permanently deletes the page's manual incidents and their timeline updates. Monitor incidents are kept"
            }
            _ => "",
        };
        if resource == "status-pages"
            && let Some(page) = &self.body
        {
            text += &visibility(page);
            if action == "update" {
                text += "; changing slug or customDomain changes the page's public address";
            }
        }
        if matches!(action, "test" | "resend-code")
            || (resource, action) == ("contact-methods", "create")
        {
            text += "; this may send a real notification";
        }
        text + "."
    }
}

/// What a table says once a change is made.
pub fn done(operation: &Operation, id: &str, minutes: i64) -> String {
    match (operation.resource, operation.action) {
        ("alerts", "enable") => format!("Alert rule {id} is enabled."),
        ("alerts", "disable") => format!("Alert rule {id} is disabled."),
        ("alerts", "snooze") if minutes == 0 => format!("Cleared the snooze on alert rule {id}."),
        ("alerts", "snooze") => format!("Snoozed alert rule {id} for {minutes} minutes."),
        ("monitors", "run") => format!("Queued a run of monitor {id}."),
        (resource, action) => format!("Completed {resource} {action}."),
    }
}

/// Who can see a status page.
fn visibility(page: &Value) -> String {
    if page["isPublic"] != true {
        return "; the page is private: without isPublic true its public address answers 404"
            .into();
    }
    let text = |key: &str| {
        let text = page[key].as_str().unwrap_or_default();
        text.trim().to_lowercase()
    };
    let address = format!("; this page is PUBLIC at /status/{}", text("slug"));
    match text("customDomain").as_str() {
        "" => address,
        domain => format!("{address} with custom domain {domain}"),
    }
}
