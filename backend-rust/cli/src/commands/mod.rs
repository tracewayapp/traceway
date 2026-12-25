//! The commands. Each one checks its arguments, asks the API and returns what it answered.
pub mod access;
pub mod dashboards;
pub mod endpoints;
pub mod exceptions;
pub mod login;
pub mod logs;
pub mod metrics;
pub mod opamp;
pub mod operations;
pub mod pages;
pub mod post_mortems;
pub mod profiles;
pub mod records;
pub mod setup;
pub mod sre;

use crate::{
    VERSION, answers,
    api::{Api, Body, Method, Query},
    args::{Args, Command, completion},
    edition::Edition,
    error::{Failure, Kind, Result, usage},
    session::Session,
};
use records::{AiTraces, Tasks, Traces};
use serde_json::{Value, json};
use std::{
    env,
    io::{self, IsTerminal, Write},
};

pub struct Context<'a> {
    pub edition: Edition,
    pub args: &'a Args,
}

impl Context<'_> {
    pub fn session(&self) -> Result<Session> {
        Session::open(self.edition, self.args.profile.as_deref())
    }

    /// The project given with `--project`, else the one chosen with `projects use`. May be empty.
    pub fn project_id(&self, session: &Session) -> String {
        let given = self.args.project.as_deref().unwrap_or_default();
        match given {
            "" => session.project().to_owned(),
            id => id.to_owned(),
        }
    }

    pub fn project(&self) -> Result<Project<Session>> {
        let session = self.session()?;
        let id = self.project_id(&session);
        if id.is_empty() {
            let message = format!(
                "no project selected: profile {:?} has no current project",
                session.profile()
            );
            return Err(Failure::new(Kind::NoProject, message));
        }
        Ok(Project { api: session, id })
    }

    /// Asks before something is changed.
    pub fn confirm(&self, summary: &[String]) -> Result<()> {
        let assume = env::var("TRACEWAY_ASSUME_YES").unwrap_or_default();
        let assume = assume.trim().to_lowercase();
        if self.args.yes || matches!(assume.as_str(), "1" | "true" | "yes") {
            return Ok(());
        }
        if !io::stdin().is_terminal() {
            return Err(usage("refusing to perform mutation without confirmation")
                .hint("pass --yes or set TRACEWAY_ASSUME_YES=1"));
        }
        for line in summary {
            println!("{line}");
        }
        let answer = ask("Continue? [y/N] ")?;
        match answer.trim().to_lowercase().as_str() {
            "y" | "yes" => Ok(()),
            _ => Err(usage("confirmation declined").without_hint()),
        }
    }
}

/// Prompts for a line of stdin, and returns it without its end.
pub fn ask(prompt: &str) -> Result<String> {
    print!("{prompt}");
    io::stdout().flush().map_err(crate::error::io_error)?;
    read_line()
}

pub fn read_line() -> Result<String> {
    let mut line = String::new();
    io::stdin()
        .read_line(&mut line)
        .map_err(|e| usage(format!("reading stdin: {e}")))?;
    line.truncate(line.trim_end_matches(['\n', '\r']).len());
    Ok(line)
}

/// The API, asked about one project.
pub struct Project<A> {
    pub api: A,
    pub id: String,
}

impl<A: Api> Project<A> {
    pub fn get(&mut self, path: &str, query: Query) -> Result {
        self.send(Method::GET, path, query, Body::None)
    }

    pub fn post(&mut self, path: &str, body: Value) -> Result {
        self.send(Method::POST, path, &[], Body::Json(body))
    }

    pub fn put(&mut self, path: &str, body: Value) -> Result {
        self.send(Method::PUT, path, &[], Body::Json(body))
    }

    pub fn delete(&mut self, path: &str) -> Result {
        self.send(Method::DELETE, path, &[], Body::None)
    }

    pub fn send(&mut self, method: Method, path: &str, query: Query, body: Body) -> Result {
        let scoped = [&[("projectId", self.id.as_str())], query].concat();
        self.api.send(method, path, &scoped, body)
    }
}

pub fn run(context: &Context) -> Result {
    match &context.args.command {
        Command::Mcp => unreachable!("the MCP server answers on its own"),
        Command::Completion { shell } => Ok(json!(completion(context.edition, *shell))),
        Command::Version => Ok(json!({"version": VERSION})),
        Command::Login(login) => login.run(context),
        Command::Logout => login::logout(context),
        Command::Profiles(command) => command.run(context),
        Command::Projects(command) => command.run(context),
        Command::OrganizationMembers(command) => command.run(context),
        Command::Tokens(command) => command.run(context),
        Command::Setup(command) => command.run(),
        Command::Pages(command) => command.run(context),
        Command::Sre(command) => command.run(context),
        Command::Opamp(command) => command.run(context),
        Command::Tasks(Tasks::Show(record)) => record.show(context, "tasks"),
        Command::AiTraces(AiTraces::Show(record)) => {
            let mut answer = record.show(context, "ai-traces")?;
            answers::ai_trace(&mut answer);
            Ok(answer)
        }
        Command::Traces(Traces::Show(record)) => {
            record.show_unscoped(context, "distributed-traces")
        }
        Command::Sessions(command) => command.run(context),
        Command::Dashboards(command) => command.run(context),
        Command::PostMortems(command) => command.run(context),
        Command::Operation(invocation) => invocation.run(context),
        Command::Exceptions(command) => command.run(context),
        Command::Logs(command) => command.run(context),
        Command::Metrics(command) => command.run(context),
        Command::Endpoints(command) => command.run(context),
    }
}
