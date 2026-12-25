//! Turns a plain blocking function into an endpoint.
//!
//! A handler talks to its databases directly, so it is an ordinary function that takes axum's
//! extractors and runs on the blocking pool. What wraps it says who may call it:
//!
//! ```ignore
//! Router::new()
//!     .route("/api/logs", post(allow(Role::Project, list).agents_read()))
//!     .route("/api/login", post(public(login).per_ip(10).body_limit(64 << 10)))
//! ```

use std::{marker::PhantomData, sync::Arc, time::Duration};

use axum::{
    extract::{FromRequest, FromRequestParts, MatchedPath, RawPathParams, Request},
    handler::Handler,
    http::{header, request::Parts},
    response::{IntoResponse, Response},
};

use super::extract::{BodyLimit, ClientIp, Query, bearer};
use crate::scope::blocking;
use crate::{
    app::App,
    error::{Result, err},
    middleware::auth,
};

/// What a credential other than a dashboard session may do with an endpoint: a personal access
/// token, the CLI or an MCP client.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Agent {
    Read,
    /// Needs a write token and the organization's opt-in, and is recorded in its agent activity.
    Write,
    Forbidden,
}

/// What the person behind the credential has to be.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Role {
    /// Anyone signed in.
    User,
    /// A member of the organization in the path.
    Member,
    /// An admin or owner of the organization in the path.
    Admin,
    /// Someone who sees the project of the request.
    Project,
    /// Someone who may change the project of the request.
    ProjectWriter,
}

#[derive(Clone, Copy, Debug)]
pub struct Access {
    pub agent: Agent,
    pub role: Role,
}

/// An endpoint for people signed in to the dashboard. Agents may use it only when it says so.
pub fn allow<H, Args, M>(role: Role, handler: H) -> Endpoint<H, Args, M> {
    let agent = Agent::Forbidden;
    Endpoint::new(Some(Access { agent, role }), handler)
}

/// An endpoint that needs no credential, or checks its own.
pub fn public<H, Args, M>(handler: H) -> Endpoint<H, Args, M> {
    Endpoint::new(None, handler)
}

pub struct Endpoint<H, Args, M> {
    handler: H,
    access: Option<Access>,
    per_ip: Option<u32>,
    per_user: Option<(u32, Duration)>,
    body_limit: BodyLimit,
    takes: PhantomData<fn(Args, M)>,
}

impl<H, Args, M> Endpoint<H, Args, M> {
    fn new(access: Option<Access>, handler: H) -> Self {
        Self {
            handler,
            access,
            per_ip: None,
            per_user: None,
            body_limit: BodyLimit::default(),
            takes: PhantomData,
        }
    }

    pub fn agents_read(self) -> Self {
        self.agents(Agent::Read)
    }

    pub fn agents_write(self) -> Self {
        self.agents(Agent::Write)
    }

    pub fn agents(mut self, agent: Agent) -> Self {
        if let Some(access) = &mut self.access {
            access.agent = agent;
        }
        self
    }

    /// Requests one address may send in a minute.
    pub fn per_ip(mut self, requests: u32) -> Self {
        self.per_ip = Some(requests);
        self
    }

    /// Requests one user may send in `window`.
    pub fn per_user(mut self, requests: u32, window: Duration) -> Self {
        self.per_user = Some((requests, window));
        self
    }

    pub fn body_limit(mut self, bytes: usize) -> Self {
        self.body_limit = BodyLimit(bytes);
        self
    }
}

impl<H: Clone, Args, M> Clone for Endpoint<H, Args, M> {
    fn clone(&self) -> Self {
        Self {
            handler: self.handler.clone(),
            takes: PhantomData,
            ..*self
        }
    }
}

/// A function of extractors that may block.
pub trait Blocking<Args>: Clone + Send + 'static {
    fn call(self, args: Args) -> Response;
}

macro_rules! blocking_functions {
    ($($arg:ident)*) => {
        impl<F, R, $($arg,)*> Blocking<($($arg,)*)> for F
        where
            F: FnOnce($($arg),*) -> R + Clone + Send + 'static,
            R: IntoResponse,
        {
            #[allow(non_snake_case)]
            fn call(self, ($($arg,)*): ($($arg,)*)) -> Response {
                self($($arg),*).into_response()
            }
        }
    };
}
blocking_functions!();
blocking_functions!(A);
blocking_functions!(A B);
blocking_functions!(A B C);
blocking_functions!(A B C D);
blocking_functions!(A B C D E);
blocking_functions!(A B C D E G);
blocking_functions!(A B C D E G H);

impl<H, Args, M> Handler<(M, Args), Arc<App>> for Endpoint<H, Args, M>
where
    H: Blocking<Args> + Sync,
    Args: FromRequest<Arc<App>, M> + Send + 'static,
    M: 'static,
{
    type Future = std::pin::Pin<Box<dyn Future<Output = Response> + Send>>;

    fn call(self, request: Request, app: Arc<App>) -> Self::Future {
        Box::pin(async move {
            self.answer(request, app)
                .await
                .unwrap_or_else(IntoResponse::into_response)
        })
    }
}

impl<H, Args, M> Endpoint<H, Args, M>
where
    H: Blocking<Args>,
    Args: FromRequest<Arc<App>, M> + Send + 'static,
{
    async fn answer(self, request: Request, app: Arc<App>) -> Result<Response> {
        let (mut parts, body) = request.into_parts();
        if let Some(limit) = self.per_ip {
            let ClientIp(ip) = ClientIp::from_request_parts(&mut parts, &app).await?;
            app.limits.check(
                format!("{ip} {} {}", parts.method, route(&parts)),
                limit,
                Duration::from_secs(60),
            )?;
        }
        let admitted = match self.access {
            Some(access) => Some(self.admit(access, &mut parts, &app).await?),
            None => None,
        };
        parts.extensions.insert(self.body_limit);
        let args = Args::from_request(Request::from_parts(parts, body), &app)
            .await
            .map_err(|rejection| refusal(rejection.into_response()));
        // One piece of work, which goes on when the client hangs up: a change is never left unrecorded.
        blocking(move || {
            let response = args.map_or_else(|rejection| rejection, |args| self.handler.call(args));
            if let Some((session, target)) = admitted.filter(|(session, _)| session.agent_write) {
                let status = response.status().as_u16();
                auth::record_agent_write(&app, &session, &target, status);
            }
            response
        })
        .await
    }

    /// Admits the caller and leaves who it is, and the project it means, to the extractors.
    async fn admit(
        &self,
        access: Access,
        parts: &mut Parts,
        app: &Arc<App>,
    ) -> Result<(auth::Session, Target)> {
        let token = bearer(&parts.headers).to_owned();
        let target = Target::read(parts, app).await?;
        let per_user = self.per_user;
        let app = app.clone();
        let (session, target) = blocking(move || {
            let session = auth::admit(&app, &token, &target, access)?;
            if let Some((requests, window)) = per_user {
                let key = format!("{} {} {}", session.user.id, target.method, target.route);
                if let Err(refused) = app.limits.check(key, requests, window) {
                    if session.agent_write {
                        auth::record_agent_write(&app, &session, &target, refused.status());
                    }
                    return Err(refused);
                }
            }
            Ok((session, target))
        })
        .await??;
        parts.extensions.insert(session.user.clone());
        if let Some(project) = session.project.clone() {
            parts.extensions.insert(project);
        }
        Ok((session, target))
    }
}

/// What a request is for, which decides who may send it.
pub struct Target {
    pub method: String,
    pub route: String,
    pub path: String,
    /// The `projectId` of a query API's path, else the query parameter.
    pub project: Option<String>,
    /// The `organizationId` of the path, when it has one.
    pub organization: Option<String>,
}

impl Target {
    async fn read(parts: &mut Parts, app: &Arc<App>) -> Result<Self> {
        let parameters = RawPathParams::from_request_parts(parts, app)
            .await
            .map_err(|_| err(400, "Invalid path"))?;
        let find = |name: &str| {
            parameters
                .iter()
                .find(|(key, _)| *key == name)
                .map(|(_, value)| value.to_owned())
        };
        let route = route(parts);
        let query_api = ["/api/prometheus/", "/api/loki/"]
            .iter()
            .any(|prefix| route.starts_with(prefix));
        Ok(Self {
            method: parts.method.to_string(),
            path: parts.uri.path().to_owned(),
            project: if query_api {
                find("projectId")
            } else {
                Query::of(parts).remove("projectId")
            },
            organization: find("organizationId"),
            route,
        })
    }
}

/// What axum's own extractors answer is plain text; a client reads the `error` of a JSON body.
fn refusal(rejection: Response) -> Response {
    match rejection.headers().get(header::CONTENT_TYPE) {
        Some(kind) if kind.as_bytes().starts_with(b"text/plain") => {
            err(rejection.status().as_u16(), "Invalid request parameters").into_response()
        }
        _ => rejection,
    }
}

fn route(parts: &Parts) -> String {
    match parts.extensions.get::<MatchedPath>() {
        Some(matched) => named(matched),
        None => parts.uri.path().to_owned(),
    }
}

/// The pattern a request matched, if it matched one.
pub fn route_of(request: &Request) -> Option<String> {
    request.extensions().get::<MatchedPath>().map(named)
}

/// Parameters are recorded as `:name`, in the agent activity log and in the names of endpoints.
fn named(matched: &MatchedPath) -> String {
    matched
        .as_str()
        .replace("{*", "*")
        .replace('{', ":")
        .replace('}', "")
}
