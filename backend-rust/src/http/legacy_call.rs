use crate::*;

impl App {
    /// The main database for a request. On PostgreSQL one that only reads does not queue behind the
    /// writer, which may be waiting for a row that another server has locked.
    #[cfg_attr(not(feature = "pgch"), allow(unused_variables))]
    pub fn serve(&self, c: &Call) -> Result<Box<dyn std::ops::DerefMut<Target = Connection> + '_>> {
        #[cfg(feature = "pgch")]
        if c.reads() {
            return Ok(Box::new(self.readers.get()?));
        }
        Ok(Box::new(self.db()?))
    }
}
pub struct Call {
    pub project: Option<account::Project>,
    pub user: Option<auth::Identity>,
    pub host: String,
    /// The address this request reached the server at (`origin::issuer`).
    pub base: String,
    pub ip: IpAddr,
    pub method: String,
    pub path: String,
    pub query: Query,
    pub raw: String,
    pub token: String,
    pub body: Vec<u8>,
    pub form: bool,
    pub no_store: std::sync::atomic::AtomicU8,
}
impl Call {
    pub fn no_store(&self, pragma: bool) {
        self.no_store
            .store(1 + pragma as u8, std::sync::atomic::Ordering::Relaxed);
    }
    pub fn project_id(&self) -> Option<&str> {
        self.query.get("projectId").map(String::as_str)
    }
    pub fn user(&self) -> Result<&auth::Identity> {
        self.user.as_ref().ok_or_else(|| err(401, ""))
    }
    /// Whether the handler behind this request leaves the main database as it is.
    #[cfg(feature = "pgch")]
    pub fn reads(&self) -> bool {
        self.method == "GET"
            || matches!(
                self.path.as_str(),
                "pages" | "pages/for-issues"
            )
            || self.path.starts_with("organizations/")
                && self.path.ends_with("/overview/pages")
    }
    fn run(&self, app: &App) -> Result<Response> {
        let route = (self.method.as_str(), self.path.as_str());
        let created = matches!(
            route,
            (
                "POST",
                "synthetics/checks"
                    | "slos"
                    | "notification-rules"
                    | "notification-channels"
            )
        );
        let resource = self.path.split('/').next().unwrap_or_default();
        let created = (route.0 == "POST"
                && monitor::paging::agent(self).is_some_and(|(path, _)| {
                    matches!(
                        path,
                        "contact-methods"
                            | "organizations/:organizationId/teams"
                            | "organizations/:organizationId/schedules"
                            | "organizations/:organizationId/schedules/:scheduleId/overrides"
                            | "organizations/:organizationId/escalation-policies"
                    )
                }))
            || created;
        let value = match route {
            ("GET", p) if p.starts_with("status/") => return monitor::status::public(app, self),
            ("GET" | "POST", p) if p.starts_with("ack/") => {
                monitor::paging::ack_link(app, self, &p[4..])?
            }
            ("GET", path) if path == "email-preview" || path.starts_with("email-preview/") => {
                return monitor::mail::preview(self);
            }
            _ => {
                let user = self.user()?;
                match route {
                    _ if monitor::status::route(self) => {
                        return monitor::status::handle(app, self, user);
                    }
                    _ if monitor::paging::agent(self).is_some()
                        || matches!(
                            route,
                            ("POST", "pages/bulk-resolve" | "pages/bulk-acknowledge")
                        ) =>
                    {
                        match monitor::paging::handle(app, self, user)? {
                            Ok(value) => value,
                            Err(conflict) => {
                                return Ok((StatusCode::CONFLICT, Json(conflict)).into_response());
                            }
                        }
                    }
                    _ => {
                        let project = account::access(app, self.project_id(), user.id)?;
                        match route {
                            ("GET", "synthetics/output" | "synthetics/screenshot") => {
                                return monitor::runner::artifact(&project.id, self);
                            }
                            _ if monitor::route(self).is_some() => {
                                monitor::handle(app, self, &project, user)?
                            }
                            _ if resource == "slos" => slo::handle(app, self, &project, user)?,
                            _ => return Err(err(404, "")),
                        }
                    }
                }
            }
        };
        Ok((
            if created {
                StatusCode::CREATED
            } else {
                StatusCode::OK
            },
            Json(value),
        )
            .into_response())
    }
}


fn ip_limit(_: &str, _: &str) -> Option<u32> {
    None
}

fn user_limit(method: &str, route: &str) -> Option<(u32, u64)> {
    Some(match (method, route) {
        ("POST", "/contact-methods") => (20, 600),
        ("PUT", "/contact-methods/:id") => (30, 600),
        ("POST", "/contact-methods/:id/test") => (10, 600),
        ("POST", "/contact-methods/:id/verify") => (10, 60),
        ("POST", "/contact-methods/:id/resend-code") => (3, 300),
        _ => return None,
    })
}
