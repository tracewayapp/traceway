//! The commands that manage monitors, alerting, on-call, status pages and SLOs. They all work alike,
//! so a table describes them, and the MCP tools for the same things are made from it too.
mod summary;
mod table;
mod validate;

use super::Context;
use crate::{
    api::{Api, Body, Method},
    args::{number, read_json, write_only},
    edition::Edition,
    error::{Result, usage},
};
use clap::{Arg, ArgMatches, Command, FromArgMatches, Subcommand, error::ErrorKind};
use serde_json::{Value, json};
use std::collections::BTreeSet;
use table::{OPERATIONS, Operation, Scope};

/// The action that checks a document without sending it.
const VALIDATE: &str = "validate";

/// An operation with everything it needs.
pub struct Request<'a> {
    operation: &'static Operation,
    organization: i64,
    id: i64,
    child: i64,
    from: &'a str,
    to: &'a str,
    minutes: i64,
    body: Option<Value>,
}

impl<'a> Request<'a> {
    /// Reads the arguments of the tool for `resource/action`.
    pub fn of_tool(name: &str, arguments: &'a Value) -> Result<Self> {
        let (resource, action) = name.split_once('/').unwrap_or_default();
        let operation = Operation::find(resource, action)
            .ok_or_else(|| usage(format!("unknown operation {name:?}")))?;
        let text = |key: &str| arguments[key].as_str().unwrap_or_default();
        let number = |key: &str| arguments[key].as_i64().unwrap_or_default();
        let body = &arguments["data"];
        Ok(Self {
            operation,
            organization: number("organization_id"),
            id: number("id"),
            child: number("child_id"),
            from: text("from"),
            to: text("to"),
            minutes: 0,
            body: (!body.is_null()).then(|| body.clone()),
        })
    }

    pub fn needs_project(&self) -> bool {
        self.operation.write || self.operation.scope == Scope::Project
    }

    /// `project` can be empty when none is needed.
    pub fn send(self, api: &mut impl Api, project: &str) -> Result {
        let operation = self.operation;
        let mut path = operation
            .path
            .replace(":id", &self.id.to_string())
            .replace(":child", &self.child.to_string());
        if operation.scope == Scope::Organization {
            path = format!("organizations/{}/{path}", self.organization);
        }
        let mut query = vec![("projectId", project)];
        if operation.action == "timeline" {
            query.extend([("from", self.from), ("to", self.to)]);
        }
        let body = match (self.body, operation.action) {
            (Some(body), _) => Body::Json(body),
            (None, "enable" | "disable") => {
                Body::Json(json!({"enabled": operation.action == "enable"}))
            }
            (None, "snooze") => Body::Json(json!({"durationMinutes": self.minutes})),
            (None, _) if operation.method == Method::POST => Body::Json(json!({})),
            (None, _) => Body::None,
        };
        api.send(operation.method.clone(), &path, &query, body)
    }
}

/// A command as it was typed.
pub struct Invocation {
    resource: String,
    action: String,
    arguments: ArgMatches,
}

fn operand(name: &'static str, help: &'static str) -> Arg {
    Arg::new(name).value_name(name.to_uppercase()).help(help)
}

fn flag(name: &'static str, help: &'static str) -> Arg {
    operand(name, help).long(name)
}

fn file() -> Arg {
    flag("file", "JSON request file, or - for stdin").required(true)
}

fn organization() -> Arg {
    flag(
        "organization",
        "Organization ID (must own the selected project)",
    )
}

fn period() -> [Arg; 2] {
    [
        flag("from", "Start time (RFC3339)"),
        flag("to", "End time (RFC3339, at most 62 days later)"),
    ]
}

/// Adds the commands to the command line. The read edition has stubs for those that change things.
pub fn register(root: Command, edition: Edition) -> Command {
    let resources: BTreeSet<_> = OPERATIONS
        .iter()
        .map(|operation| operation.resource)
        .collect();
    resources.into_iter().fold(root, |root, resource| {
        let operations = OPERATIONS.iter().filter(|op| op.resource == resource);
        let mut group = Command::new(resource)
            .about(table::about(resource))
            .subcommand_required(true)
            .arg_required_else_help(true);
        for operation in operations.clone() {
            group = group.subcommand(match operation.write && !edition.can_write() {
                true => write_only(operation.action),
                false => command(operation),
            });
        }
        if operations.clone().any(|operation| operation.body) {
            group = group.subcommand(
                Command::new(VALIDATE)
                    .about("Validate JSON structure offline; server checks referenced entities and nested configuration")
                    .arg(operand("action", "The command the request is for, e.g. create").required(true))
                    .arg(operand("ids", "The ids that command takes").num_args(0..))
                    .arg(file())
                    .arg(organization())
                    .args(period()),
            );
        }
        root.subcommand(group)
    })
}

fn command(operation: &Operation) -> Command {
    let mut command = Command::new(operation.action).about(operation.about);
    if operation.has_id() {
        command = command.arg(operand("id", "Id, as the lists show it").required(true));
    }
    if operation.has_child() {
        command = command.arg(
            operand("child", "Id of the override")
                .required(true)
                .value_name("OVERRIDE_ID"),
        );
    }
    if operation.scope == Scope::Organization {
        command = command.arg(organization());
    }
    if operation.body {
        command = command.arg(file());
    }
    match operation.action {
        "timeline" => command.args(period()),
        "snooze" => command.arg(
            flag("minutes", "Snooze duration in minutes; 0 clears the snooze")
                .default_value("60")
                .allow_negative_numbers(true)
                .value_parser(clap::value_parser!(i64)),
        ),
        _ => command,
    }
}

impl Subcommand for Invocation {
    // What there is depends on the edition, so `register` adds it.
    fn augment_subcommands(command: Command) -> Command {
        command
    }

    fn augment_subcommands_for_update(command: Command) -> Command {
        command
    }

    fn has_subcommand(name: &str) -> bool {
        OPERATIONS
            .iter()
            .any(|operation| operation.resource == name)
    }
}

impl FromArgMatches for Invocation {
    fn from_arg_matches(matches: &ArgMatches) -> std::result::Result<Self, clap::Error> {
        let missing = || clap::Error::raw(ErrorKind::MissingSubcommand, "missing command");
        let (resource, group) = matches.subcommand().ok_or_else(missing)?;
        let (action, arguments) = group.subcommand().ok_or_else(missing)?;
        Ok(Self {
            resource: resource.into(),
            action: action.into(),
            arguments: arguments.clone(),
        })
    }

    fn update_from_arg_matches(
        &mut self,
        matches: &ArgMatches,
    ) -> std::result::Result<(), clap::Error> {
        *self = Self::from_arg_matches(matches)?;
        Ok(())
    }
}

impl Invocation {
    pub fn is_list_of(&self, resource: &str) -> bool {
        self.resource == resource && self.action == "list"
    }

    /// The value of an argument, empty for one that this command does not have.
    fn text(&self, name: &str) -> &str {
        let value = self.arguments.try_get_one::<String>(name).ok().flatten();
        value.map_or("", String::as_str)
    }

    fn minutes(&self) -> i64 {
        let minutes = self.arguments.try_get_one("minutes").ok().flatten();
        minutes.copied().unwrap_or_default()
    }

    fn request(&self) -> Result<Request<'_>> {
        let action = match self.action.as_str() {
            VALIDATE => self.text("action"),
            action => action,
        };
        let operation = Operation::find(&self.resource, action)
            .ok_or_else(|| usage(format!("{} has no action {action:?}", self.resource)))?;
        let (id, child) = self.ids(operation)?;
        let body = match operation.body {
            true => Some(read_json(self.text("file"))?),
            false => None,
        };
        Ok(Request {
            operation,
            organization: self.text("organization").parse().unwrap_or_default(),
            id,
            child,
            from: self.text("from"),
            to: self.text("to"),
            minutes: self.minutes(),
            body,
        })
    }

    fn ids(&self, operation: &Operation) -> Result<(i64, i64)> {
        let mut given = ["id", "child", "ids"].into_iter().flat_map(|name| {
            let ids = self.arguments.try_get_many::<String>(name);
            ids.ok().flatten().into_iter().flatten()
        });
        let mut next = |wanted: bool, name: &str| match wanted {
            true => number(given.next().map_or("", String::as_str), name),
            false => Ok(0),
        };
        let name = match self.resource.as_str() {
            "monitors" => "monitor id",
            "alerts" => "rule id",
            _ => "id",
        };
        let id = next(operation.has_id(), name)?;
        let child = next(operation.has_child(), "override id")?;
        match given.next() {
            None => Ok((id, child)),
            Some(id) => Err(usage(format!("there is no use for the id {id:?}"))),
        }
    }

    pub fn run(&self, context: &Context) -> Result {
        let request = self.request()?;
        request.check()?;
        if self.action == VALIDATE {
            return Ok(json!({
                "valid": true,
                "validation": "structure only; server validates references and nested configuration",
            }));
        }
        let mut project = if request.needs_project() {
            context.project()?
        } else {
            let session = context.session()?;
            let id = context.project_id(&session);
            super::Project { api: session, id }
        };
        if request.operation.write {
            context.confirm(&[request.summary()])?;
        }
        request.send(&mut project.api, &project.id)
    }

    /// What a table says instead of the answer, for a change that was made.
    pub fn done(&self) -> Option<String> {
        let operation = Operation::find(&self.resource, &self.action)?;
        let done = || summary::done(operation, self.text("id"), self.minutes());
        operation.write.then(done)
    }
}
