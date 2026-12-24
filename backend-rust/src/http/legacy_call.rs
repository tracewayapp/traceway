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
    pub sso_cookie: String,
    /// The Cookie header without the one of a pending sign-in.
    pub cookies: String,
    pub host: String,
    /// The address this request reached the server at (`origin::issuer`).
    pub base: String,
    pub ip: IpAddr,
    pub method: String,
    pub path: String,
    pub query: Query,
    pub raw: String,
    pub tags: Vec<String>,
    pub visitor_filters: Vec<String>,
    pub timeframes: usize,
    pub token: String,
    pub body: Vec<u8>,
    pub form: bool,
    pub categorize: bool,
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
                "pages" | "pages/for-issues" | "sdk-config/preview"
            )
            || self.path.starts_with("organizations/")
                && (self.path.ends_with("/overview/pages")
                    || self.path.ends_with("/overview/incidents"))
    }
    fn run(&self, app: &App) -> Result<Response> {
        let route = (self.method.as_str(), self.path.as_str());
        let created = matches!(
            route,
            (
                "POST",
                "register"
                    | "oauth/register"
                    | "auth/finish-setup"
                    | "organizations"
                    | "setup-tokens"
                    | "projects/batch"
                    | "projects"
                    | "personal-access-tokens"
                    | "synthetics/checks"
                    | "slos"
                    | "notification-rules"
                    | "notification-channels"
            )
        );
        let resource = self.path.split('/').next().unwrap_or_default();
        let created = matches!(route, ("POST", "sdk-config/rules" | "sdk-config/captures"))
            || (route.0 == "POST"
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
            || created
            || (route.0 == "POST"
                && matches!(
                    resource,
                    "post-mortems" | "dashboards" | "dashboard-templates"
                ));
        let value = match route {
            ("GET", p) if p.starts_with("status/") => return monitor::status::public(app, self),
            ("GET" | "POST", p) if p.starts_with("ack/") => {
                monitor::paging::ack_link(app, self, &p[4..])?
            }
            ("GET", "setup/session" | "setup/plan") | ("PUT", "setup/plan") => {
                setup::session(app, self)?
            }
            ("GET", path) if path.starts_with("embedded-dashboards/") => {
                dashboards::embed::read(app, self)?
            }
            ("GET", path) if path == "email-preview" || path.starts_with("email-preview/") => {
                return monitor::mail::preview(self);
            }
            ("GET", "auth/providers") => sso::list(app),
            ("GET", path)
                if path.starts_with("auth/start/") || path.starts_with("auth/callback/") =>
            {
                return sso::browser(app, self);
            }
            (_, path)
                if (matches!(path, "login" | "register" | "forgot-password")
                    || path.starts_with("password-reset/"))
                    && !sso::password_enabled() =>
            {
                return Err(err(
                    403,
                    "Password login is disabled. Please use SSO to sign in.",
                ));
            }
            ("GET", "health/deep") => return overview::health(app, self),
            // Go does not register it there.
            ("GET", "has-organizations") if cloud_mode() => return Err(err(404, "Not found")),
            ("GET", "has-organizations") => {
                json!({"hasOrganizations":app.read()?.prepare_cached("SELECT 1 FROM organizations")?.exists([])?})
            }
            ("POST", "forgot-password") => recovery::reset(app, self)?,
            ("POST" | "GET", p) if p.starts_with("password-reset/") => recovery::reset(app, self)?,
            (_, p)
                if p.starts_with("invitations/")
                    || p == "me/invitations"
                    || p.starts_with("me/invitations/") =>
            {
                return recovery::accept(app, self);
            }
            ("POST", "login" | "register") => auth::login(app, self)?,
            ("POST", "oauth/register") => return oauth::register(app, self),
            ("POST", "auth/device/authorize") => device::start(app, self)?,
            ("POST", "auth/token" | "auth/device/token") => {
                let key = format!("{} token", self.ip);
                if let Err(refused) = app.limits.check(key, 60, Duration::from_secs(60)) {
                    let device = auth::parameters(self).is_ok_and(|q| auth::is_device(&q));
                    // RFC 8628 defines it for a polling device, and no other grant knows it.
                    return Err(if device { err(400, "slow_down") } else { refused });
                }
                auth::grant(app, self)?
            }
            ("POST", "auth/logout") => auth::grant(app, self)?,
            _ => {
                let user = self.user()?;
                if matches!(self.method.as_str(), "GET" | "POST")
                    && let Some((_, log, endpoint)) = query::route(&self.path)
                {
                    let project = self.project.as_ref().ok_or_else(|| err(400, "projectId is required"))?;
                    let answer = query::api(app, self, &project.id, log, endpoint)?;
                    return Ok(Json(answer).into_response());
                }
                match route {
                    ("POST", "setup-tokens" | "projects/batch") | ("GET", "setup/drafts") => {
                        setup::dashboard(app, self, user.id)?
                    }
                    ("POST", path) if path.starts_with("setup/drafts/") => {
                        setup::dashboard(app, self, user.id)?
                    }
                    ("GET", "oauth/client") | ("POST", "oauth/approve" | "oauth/deny") => {
                        oauth::consent(app, self, user.id)?
                    }
                    ("GET", "device") | ("POST", "device/approve" | "device/deny") => {
                        device::consent(app, self, user.id)?
                    }
                    ("POST", p) if p.starts_with("distributed-traces/") => {
                        details::distributed(app, self, user.id)?
                    }
                    _ if overview::org_path(self) => overview::organization(app, self, user.id)?,
                    ("GET", "metrics/discover/org") => metrics::organization(app, self, user.id)?,
                    ("GET", "personal-access-tokens") => tokens::list(app, user.id)?,
                    ("GET", "me/agent-connections") => tokens::connections(app, user.id)?,
                    ("POST", "personal-access-tokens") if user.kind == "session" => {
                        tokens::create(app, self, user)?
                    }
                    ("DELETE", p) if p.starts_with("personal-access-tokens/") => {
                        tokens::revoke(app, self, user.id)?
                    }
                    ("GET", "projects") => {
                        Value::Array(account::projects(&*app.read()?, user.id, &self.base)?)
                    }
                    ("POST", "auth/finish-setup" | "organizations") => {
                        sso::create(app, self, user.id)?
                    }
                    ("GET", "me/login-bundle") => {
                        account::bundle(&*app.read()?, user.id, &self.base)?
                    }
                    ("GET", "me/preferences")
                    | ("PUT", "me/preferences/span-viewer" | "me/preferences/language") => {
                        account::preferences(app, self, user.id)?
                    }
                    _ if monitor::status::route(self) => {
                        overview::incidents(app, self, user.id)?;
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
                    (_, p)
                        if p.starts_with("organizations/")
                            && p.split('/').nth(2) == Some("invitations") =>
                    {
                        return recovery::admin(app, self, user.id);
                    }
                    ("GET" | "PUT" | "DELETE", p) if p.starts_with("organizations/") => {
                        members::handle(app, self, user.id)?
                    }
                    _ if matches!(resource, "dashboard-templates" | "dashboards")
                        && dashboards::unscoped(app, self, user.id)
                        && !(user.kind != "session"
                            && documents::agent(self).is_some_and(|r| r.1)) =>
                    {
                        let mut db = app.serve(self)?;
                        let tx = db.transaction()?;
                        let result = dashboards::handle(
                            &tx,
                            self,
                            None,
                            user,
                            &self.path.split('/').collect::<Vec<_>>(),
                        )?;
                        tx.commit()?;
                        result
                    }
                    _ => {
                        let project = account::access(app, self.project_id(), user.id)?;
                        match route {
                            ("POST", path)
                                if path.starts_with("dashboards/")
                                    && path.ends_with("/embed-token") =>
                            {
                                dashboards::embed::issue(
                                    app,
                                    self,
                                    &project,
                                    path[11..].trim_end_matches("/embed-token"),
                                )?
                            }

                            _ if matches!(
                                resource,
                                "dashboards"
                                    | "dashboard-templates"
                                    | "starred-widgets"
                                    | "post-mortems"
                            ) =>
                            {
                                documents::handle(app, self, &project, user)?
                            }
                            ("GET", "synthetics/output" | "synthetics/screenshot") => {
                                return monitor::runner::artifact(&project.id, self);
                            }
                            _ if monitor::route(self).is_some() => {
                                monitor::handle(app, self, &project, user)?
                            }
                            ("POST", "personal-access-tokens") => tokens::create(app, self, user)?,
                            ("POST", "projects/source-map-token") => {
                                if project.readonly {
                                    return Err(err(403, "Access denied"));
                                }
                                let token = Uuid::new_v4().simple().to_string();
                                let db = app.db()?;
                                db.execute(
                                    "UPDATE projects SET source_map_token=? WHERE id=?",
                                    params![token, project.id],
                                )?;
                                changed(&db, "project_cache_changed", &project.id)?;
                                json!({"sourceMapToken":token})
                            }
                            ("PUT" | "DELETE", "projects") => {
                                account::edit(app, self, &project, user.id)?
                            }
                            ("POST", "projects") => {
                                account::create(app, self, user.id, project.org)?
                            }
                            (
                                "POST",
                                "exception-stack-traces/archive"
                                | "exception-stack-traces/unarchive",
                            ) => issues::archive(app, self, &project, user)?,
                            ("POST", p) if issues::read_path(p) => {
                                issues::read(app, self, &project.id)?
                            }
                            ("GET", "visitor-paths") => {
                                sessions::visitor::query(app, self, &project.id)?
                            }
                            ("GET", "dashboard/overview") => overview::home(app, &project.id)?,
                            (
                                "GET",
                                "dashboard"
                                | "metrics/application"
                                | "metrics/stats"
                                | "metrics/server",
                            )
                            | ("POST", "stats") => overview::metrics(app, self, &project.id)?,
                            _ if profiles::agent(self) || route == ("POST", "profiles/pprof") => {
                                return profiles::query(app, self, &project.id);
                            }
                            _ if ai::read(self) => ai::handle(app, self, &project.id)?,
                            _ if resource == "slos" => slo::handle(app, self, &project, user)?,
                            _ if resource == "sdk-config" => {
                                sdk::handle(app, self, &project, user)?
                            }
                            _ if resource == "sessions" => {
                                sessions::handle(app, self, &project.id)?
                            }
                            _ if details::read(self) && resource != "sessions" => {
                                details::handle(app, self, &project.id)?
                            }
                            ("POST", "spans/search" | "spans/distribution" | "spans/series") => {
                                spans::search(app, self, &project)?
                            }
                            ("GET", path) if path.starts_with("otel/spans/") => {
                                return spans::raw(app, self, &project.id);
                            }
                            ("GET", path) if path.starts_with("spans/traces/") => {
                                spans::graph(app, self, &project)?
                            }
                            (
                                "POST",
                                "logs"
                                | "logs/histogram"
                                | "logs/attribute-distribution"
                                | "logs/attribute-series",
                            ) => logs::query(app, self, &project)?,
                            ("PUT", "metrics/registry") => metrics::update(app, self, &project)?,
                            ("POST", "metrics/exemplars") => {
                                metrics::exemplars(app, self, &project.id)?
                            }
                            ("POST", "metrics/query") => metrics::query(app, self, &project.id)?,
                            (
                                "GET",
                                "metrics/discover"
                                | "metrics/discover/tags"
                                | "metrics/discover/instances",
                            ) => metrics::discover(app, self, &project.id)?,
                            ("POST" | "GET", "endpoints/slow") => {
                                account::slow(app, self, &project)?
                            }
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


fn ip_limit(method: &str, route: &str) -> Option<u32> {
    Some(match (method, route) {
        ("POST", "/forgot-password") => 5,
        (
            "POST",
            "/login"
            | "/register"
            | "/auth/device/authorize"
            | "/oauth/register"
            | "/password-reset/:token"
            | "/invitations/:token/accept"
            | "/ack/:token",
        ) => 10,
        ("GET", "/auth/start/:provider" | "/auth/callback/:provider")
        | ("POST", "/auth/logout")
        | ("PUT", "/setup/plan") => 20,
        (
            "GET",
            "/password-reset/:token" | "/invitations/:token" | "/status/:slug" | "/ack/:token",
        ) => 30,
        (
            "GET",
            "/setup/session" | "/setup/plan" | "/status/:slug/logo" | "/embedded-dashboards/:uuid",
        ) => 60,
        ("GET", "/embedded-dashboards/:uuid/widgets/:wid") => 600,
        _ => return None,
    })
}

fn user_limit(method: &str, route: &str) -> Option<(u32, u64)> {
    Some(match (method, route) {
        ("POST", "/setup-tokens") => (10, 3600),
        ("GET", "/setup/drafts") => (60, 60),
        ("POST", "/contact-methods") => (20, 600),
        ("PUT", "/contact-methods/:id") => (30, 600),
        ("POST", "/contact-methods/:id/test") => (10, 600),
        ("POST", "/contact-methods/:id/verify") => (10, 60),
        ("POST", "/contact-methods/:id/resend-code") => (3, 300),
        _ => return None,
    })
}
