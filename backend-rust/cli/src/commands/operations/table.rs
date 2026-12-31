//! What can be done with the resources that are managed through one route each.
use crate::api::Method;
use Scope::*;

#[derive(Clone, Copy, PartialEq)]
pub enum Scope {
    Project,
    Organization,
    User,
}

pub struct Operation {
    pub resource: &'static str,
    pub action: &'static str,
    pub method: Method,
    pub scope: Scope,
    /// With `:id` and `:child` in place of ids, and below the organization for one of its scope.
    pub path: &'static str,
    /// What `--help` says about it.
    pub about: &'static str,
    /// Whether it takes a document.
    pub body: bool,
    pub write: bool,
}

impl Operation {
    pub fn find(resource: &str, action: &str) -> Option<&'static Self> {
        OPERATIONS
            .iter()
            .find(|operation| operation.resource == resource && operation.action == action)
    }

    pub fn has_id(&self) -> bool {
        self.path.contains(":id")
    }

    pub fn has_child(&self) -> bool {
        self.path.contains(":child")
    }

    const fn new(
        (resource, action): (&'static str, &'static str),
        method: Method,
        scope: Scope,
        path: &'static str,
    ) -> Self {
        Self {
            resource,
            action,
            method,
            scope,
            path,
            about: "",
            body: false,
            write: false,
        }
    }

    const fn about(mut self, about: &'static str) -> Self {
        self.about = about;
        self
    }

    const fn document(mut self) -> Self {
        self.body = true;
        self
    }

    const fn write(mut self) -> Self {
        self.write = true;
        self
    }
}

const fn get(
    resource: &'static str,
    action: &'static str,
    scope: Scope,
    path: &'static str,
) -> Operation {
    Operation::new((resource, action), Method::GET, scope, path)
}

/// Asks with a document.
const fn query(resource: &'static str, action: &'static str, path: &'static str) -> Operation {
    Operation::new((resource, action), Method::POST, Project, path).document()
}

/// Acts on something, without a document.
const fn act(
    resource: &'static str,
    action: &'static str,
    scope: Scope,
    path: &'static str,
) -> Operation {
    Operation::new((resource, action), Method::POST, scope, path).write()
}

const fn create(
    resource: &'static str,
    action: &'static str,
    scope: Scope,
    path: &'static str,
) -> Operation {
    act(resource, action, scope, path).document()
}

const fn replace(
    resource: &'static str,
    action: &'static str,
    scope: Scope,
    path: &'static str,
) -> Operation {
    Operation::new((resource, action), Method::PUT, scope, path)
        .document()
        .write()
}

const fn delete(
    resource: &'static str,
    action: &'static str,
    scope: Scope,
    path: &'static str,
) -> Operation {
    Operation::new((resource, action), Method::DELETE, scope, path).write()
}

/// What `--help` says about the resources.
pub fn about(resource: &str) -> &'static str {
    match resource {
        "alerts" => "Alert rules that notify channels and page on-call",
        "channels" => "Notification channels that alert rules send to",
        "contact-methods" => "How on-call pages reach you: your own contact methods",
        "escalation-policies" => "Who an on-call page notifies, and in which order",
        "monitors" => "Uptime monitors (synthetic checks)",
        "notification-chains" => "Which of your contact methods are tried when you are paged",
        "notification-history" => "Notifications the project sent",
        "oncall" => "Who is on call",
        "schedules" => "On-call schedules, their timelines and overrides",
        "slos" => "Service level objectives: definitions, current SLI and error budget",
        "status-pages" => "Public status pages",
        "teams" => "Teams, their members and projects",
        _ => "",
    }
}

#[rustfmt::skip]
pub static OPERATIONS: &[Operation] = &[
    get("monitors", "list", Project, "synthetics/checks")
        .about("List the project's monitors and their current status"),
    create("monitors", "create", Project, "synthetics/checks")
        .about("Create an HTTP or TCP monitor"),
    replace("monitors", "update", Project, "synthetics/checks/:id")
        .about("Replace a monitor's configuration"),
    delete("monitors", "delete", Project, "synthetics/checks/:id")
        .about("Delete a monitor with its incidents"),
    get("monitors", "show", Project, "synthetics/checks/:id")
        .about("Show one monitor with its recent incidents"),
    act("monitors", "run", Project, "synthetics/checks/:id/run")
        .about("Queue an immediate run of a monitor"),

    get("alerts", "list", Project, "notification-rules")
        .about("List the project's alert rules"),
    create("alerts", "create", Project, "notification-rules")
        .about("Create an alert rule"),
    replace("alerts", "update", Project, "notification-rules/:id")
        .about("Replace an alert rule"),
    delete("alerts", "delete", Project, "notification-rules/:id")
        .about("Delete an alert rule"),
    act("alerts", "enable", Project, "notification-rules/:id/toggle")
        .about("Enable an alert rule"),
    act("alerts", "disable", Project, "notification-rules/:id/toggle")
        .about("Disable an alert rule"),
    act("alerts", "snooze", Project, "notification-rules/:id/snooze")
        .about("Snooze an alert rule (muted for N minutes, then back on its own)"),

    get("channels", "list", Project, "notification-channels")
        .about("List the project's notification channels"),
    create("channels", "create", Project, "notification-channels")
        .about("Create a notification channel"),
    replace("channels", "update", Project, "notification-channels/:id")
        .about("Replace a notification channel"),
    delete("channels", "delete", Project, "notification-channels/:id")
        .about("Delete a notification channel and the alert rules attached to it"),
    act("channels", "test", Project, "notification-channels/:id/test")
        .about("Send a real test notification to a channel"),

    get("teams", "list", Organization, "teams")
        .about("List teams with their members and projects"),
    create("teams", "create", Organization, "teams")
        .about("Create a team"),
    replace("teams", "update", Organization, "teams/:id")
        .about("Update a team"),
    delete("teams", "delete", Organization, "teams/:id")
        .about("Delete a team and its schedules"),
    replace("teams", "set-members", Organization, "teams/:id/members")
        .about("Replace all members of a team"),
    replace("teams", "set-projects", Organization, "teams/:id/projects")
        .about("Replace all projects of a team"),

    get("schedules", "list", Organization, "schedules")
        .about("List on-call schedules"),
    create("schedules", "create", Organization, "schedules")
        .about("Create an on-call schedule"),
    replace("schedules", "update", Organization, "schedules/:id")
        .about("Replace an on-call schedule"),
    delete("schedules", "delete", Organization, "schedules/:id")
        .about("Delete an on-call schedule"),
    get("schedules", "show", Organization, "schedules/:id")
        .about("Show one on-call schedule with its layers and overrides"),
    get("schedules", "timeline", Organization, "schedules/:id/timeline")
        .about("Show who is on call over a period, overrides included"),
    create("schedules", "create-override", Organization, "schedules/:id/overrides")
        .about("Put someone else on call for a period"),
    delete("schedules", "delete-override", Organization, "schedules/:id/overrides/:child")
        .about("Delete an override, so that the rotation resumes"),

    get("escalation-policies", "list", Organization, "escalation-policies")
        .about("List escalation policies"),
    create("escalation-policies", "create", Organization, "escalation-policies")
        .about("Create an escalation policy"),
    replace("escalation-policies", "update", Organization, "escalation-policies/:id")
        .about("Replace an escalation policy"),
    delete("escalation-policies", "delete", Organization, "escalation-policies/:id")
        .about("Delete an escalation policy"),

    get("contact-methods", "list", User, "contact-methods")
        .about("List your own contact methods"),
    create("contact-methods", "create", User, "contact-methods")
        .about("Create a contact method for yourself"),
    replace("contact-methods", "update", User, "contact-methods/:id")
        .about("Update one of your contact methods"),
    delete("contact-methods", "delete", User, "contact-methods/:id")
        .about("Delete one of your contact methods"),
    act("contact-methods", "test", User, "contact-methods/:id/test")
        .about("Send a real test notification to one of your contact methods"),
    create("contact-methods", "verify", User, "contact-methods/:id/verify")
        .about("Verify your SMS contact method with the code it received"),
    act("contact-methods", "resend-code", User, "contact-methods/:id/resend-code")
        .about("Send a new SMS verification code"),

    get("status-pages", "list", Organization, "status-pages")
        .about("List status pages"),
    create("status-pages", "create", Organization, "status-pages")
        .about("Create a status page"),
    replace("status-pages", "update", Organization, "status-pages/:id")
        .about("Replace a status page"),
    delete("status-pages", "delete", Organization, "status-pages/:id")
        .about("Delete a status page and its manual incidents"),

    get("slos", "list", Project, "slos")
        .about("List SLOs with their current SLI and error budget"),
    create("slos", "create", Project, "slos")
        .about("Create an SLO"),
    replace("slos", "update", Project, "slos/:id")
        .about("Replace an SLO"),
    delete("slos", "delete", Project, "slos/:id")
        .about("Delete an SLO, its history and the alert rules that reference it"),
    get("slos", "show", Project, "slos/:id")
        .about("Show one SLO and the alert rules that reference it"),
    query("slos", "series", "slos/:id/series")
        .about("Show the good and total events of an SLO over time"),
    query("slos", "preview", "slos/preview")
        .about("Compute what an SLO would measure over the last 24 hours, without saving it"),

    get("notification-chains", "show", User, "user-notification-rules")
        .about("Show your own high and low urgency notification chains"),
    replace("notification-chains", "replace", User, "user-notification-rules")
        .about("Replace both of your notification chains"),
    query("notification-history", "list", "notification-history")
        .about("List the notifications the project sent"),
    get("oncall", "now", Organization, "oncall/now")
        .about("Show who is on call across the organization"),
    get("oncall", "current", Project, "oncall/current")
        .about("Show who is on call for the selected project"),
];
