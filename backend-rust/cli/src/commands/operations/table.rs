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
            body: false,
            write: false,
        }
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

#[rustfmt::skip]
pub static OPERATIONS: &[Operation] = &[
    get("monitors", "list", Project, "synthetics/checks"),
    create("monitors", "create", Project, "synthetics/checks"),
    replace("monitors", "update", Project, "synthetics/checks/:id"),
    delete("monitors", "delete", Project, "synthetics/checks/:id"),
    get("monitors", "show", Project, "synthetics/checks/:id"),
    act("monitors", "run", Project, "synthetics/checks/:id/run"),

    get("alerts", "list", Project, "notification-rules"),
    create("alerts", "create", Project, "notification-rules"),
    replace("alerts", "update", Project, "notification-rules/:id"),
    delete("alerts", "delete", Project, "notification-rules/:id"),
    act("alerts", "enable", Project, "notification-rules/:id/toggle"),
    act("alerts", "disable", Project, "notification-rules/:id/toggle"),
    act("alerts", "snooze", Project, "notification-rules/:id/snooze"),

    get("channels", "list", Project, "notification-channels"),
    create("channels", "create", Project, "notification-channels"),
    replace("channels", "update", Project, "notification-channels/:id"),
    delete("channels", "delete", Project, "notification-channels/:id"),
    act("channels", "test", Project, "notification-channels/:id/test"),

    get("teams", "list", Organization, "teams"),
    create("teams", "create", Organization, "teams"),
    replace("teams", "update", Organization, "teams/:id"),
    delete("teams", "delete", Organization, "teams/:id"),
    replace("teams", "set-members", Organization, "teams/:id/members"),
    replace("teams", "set-projects", Organization, "teams/:id/projects"),

    get("schedules", "list", Organization, "schedules"),
    create("schedules", "create", Organization, "schedules"),
    replace("schedules", "update", Organization, "schedules/:id"),
    delete("schedules", "delete", Organization, "schedules/:id"),
    get("schedules", "show", Organization, "schedules/:id"),
    get("schedules", "timeline", Organization, "schedules/:id/timeline"),
    create("schedules", "create-override", Organization, "schedules/:id/overrides"),
    delete("schedules", "delete-override", Organization, "schedules/:id/overrides/:child"),

    get("escalation-policies", "list", Organization, "escalation-policies"),
    create("escalation-policies", "create", Organization, "escalation-policies"),
    replace("escalation-policies", "update", Organization, "escalation-policies/:id"),
    delete("escalation-policies", "delete", Organization, "escalation-policies/:id"),

    get("contact-methods", "list", User, "contact-methods"),
    create("contact-methods", "create", User, "contact-methods"),
    replace("contact-methods", "update", User, "contact-methods/:id"),
    delete("contact-methods", "delete", User, "contact-methods/:id"),
    act("contact-methods", "test", User, "contact-methods/:id/test"),
    create("contact-methods", "verify", User, "contact-methods/:id/verify"),
    act("contact-methods", "resend-code", User, "contact-methods/:id/resend-code"),

    get("status-pages", "list", Organization, "status-pages"),
    create("status-pages", "create", Organization, "status-pages"),
    replace("status-pages", "update", Organization, "status-pages/:id"),
    delete("status-pages", "delete", Organization, "status-pages/:id"),

    get("slos", "list", Project, "slos"),
    create("slos", "create", Project, "slos"),
    replace("slos", "update", Project, "slos/:id"),
    delete("slos", "delete", Project, "slos/:id"),
    get("slos", "show", Project, "slos/:id"),
    query("slos", "series", "slos/:id/series"),
    query("slos", "preview", "slos/preview"),

    get("notification-chains", "show", User, "user-notification-rules"),
    replace("notification-chains", "replace", User, "user-notification-rules"),
    query("notification-history", "list", "notification-history"),
    get("oncall", "now", Organization, "oncall/now"),
    get("oncall", "current", Project, "oncall/current"),
];
