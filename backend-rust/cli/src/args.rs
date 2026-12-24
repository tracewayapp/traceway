//! The command line, and the arguments that several commands take.
use crate::{
    commands::{
        access, dashboards, endpoints, exceptions, login::Login, logs, metrics, opamp, operations,
        pages, post_mortems, profiles, records, setup, sre,
    },
    edition::Edition,
    error::{Result, usage},
    output::Mode,
};
use clap::{Arg, ArgMatches, CommandFactory, Parser, Subcommand};
use serde_json::{Value, json};
use std::{fs, io, io::Read};

#[derive(Parser)]
#[command(version = crate::VERSION, about = "Traceway observability CLI")]
pub struct Args {
    #[arg(long, global = true)]
    pub profile: Option<String>,
    #[arg(long, global = true)]
    pub project: Option<String>,
    #[arg(short, long, global = true)]
    pub output: Option<Mode>,
    #[arg(long, global = true, default_value = "")]
    pub fields: String,
    #[arg(long, global = true)]
    pub yes: bool,
    #[command(subcommand)]
    pub command: Command,
}

#[derive(Subcommand)]
pub enum Command {
    Mcp,
    #[command(subcommand)]
    Setup(setup::Command),
    #[command(subcommand)]
    Pages(pages::Command),
    /// Traceway Cloud's AI SRE agent: status, reports, investigate an issue, turn it on or off
    #[command(subcommand)]
    Sre(sre::Command),
    #[command(subcommand)]
    Opamp(opamp::Command),
    #[command(subcommand)]
    Tasks(records::Show),
    #[command(subcommand)]
    Traces(records::Show),
    #[command(subcommand)]
    AiTraces(records::Show),
    #[command(subcommand)]
    Sessions(records::Sessions),
    #[command(subcommand)]
    Dashboards(dashboards::Command),
    #[command(subcommand)]
    PostMortems(post_mortems::Command),
    #[command(flatten)]
    Operation(operations::Invocation),
    Login(Login),
    Logout,
    Version,
    #[command(subcommand)]
    Profiles(profiles::Command),
    #[command(subcommand)]
    OrganizationMembers(access::Members),
    #[command(subcommand)]
    Projects(profiles::Projects),
    #[command(subcommand)]
    Tokens(access::Tokens),
    #[command(subcommand)]
    Exceptions(exceptions::Command),
    #[command(subcommand)]
    Logs(logs::Command),
    #[command(subcommand)]
    Metrics(metrics::Command),
    #[command(subcommand)]
    Endpoints(endpoints::Command),
}

/// The argument that tells a command the read edition points elsewhere for.
const WRITE_ONLY: &str = "write-only";
/// The argument that tells a command the read edition does not know.
const ABSENT: &str = "absent";

/// Stands in the read edition for a command that changes something, to say where to find it.
pub fn write_only(name: &'static str) -> clap::Command {
    stub(name, WRITE_ONLY)
}

/// Takes any arguments.
fn stub(name: &'static str, kind: &'static str) -> clap::Command {
    let rest = Arg::new(kind)
        .default_value("")
        .num_args(0..)
        .trailing_var_arg(true)
        .allow_hyphen_values(true);
    clap::Command::new(name)
        .hide(true)
        .disable_help_flag(true)
        .arg(rest)
}

/// What the read edition leaves to the other one.
const WRITES: [(&str, &[&str]); 4] = [
    ("pages", &["ack", "resolve"]),
    ("post-mortems", &["create", "update"]),
    ("exceptions", &["archive", "unarchive"]),
    ("endpoints", &["mark-slow"]),
];

fn stubs(command: clap::Command, kind: &'static str, names: &[&'static str]) -> clap::Command {
    names.iter().fold(command, |command, &name| {
        command.mut_subcommand(name, |_| stub(name, kind))
    })
}

/// The command line of an edition.
pub fn command(edition: Edition) -> clap::Command {
    let name = edition.binary();
    let mut command = operations::register(Args::command().name(name).bin_name(name), edition);
    if edition.can_write() {
        let offered = sre::is_offered(edition);
        return command.mut_subcommand("sre", |sre| sre.hide(!offered));
    }
    for (resource, actions) in WRITES {
        command = command.mut_subcommand(resource, |group| stubs(group, WRITE_ONLY, actions));
    }
    command = command.mut_subcommand("opamp", |opamp| {
        opamp.mut_subcommand("rules", |rules| {
            stubs(
                rules,
                WRITE_ONLY,
                &["create", "update", "reorder", "delete"],
            )
        })
    });
    command = command.mut_subcommand("dashboards", |dashboards| {
        stubs(dashboards, ABSENT, &["import", "embed"])
    });
    stubs(command, ABSENT, &["sre", "tokens"])
}

/// The command that was typed, as its words.
pub enum Typed {
    Command(String),
    WriteOnly(String),
    Unknown,
}

pub fn typed(matches: &ArgMatches) -> Typed {
    let mut words = vec![];
    let mut inner = matches;
    while let Some((word, next)) = inner.subcommand() {
        words.push(word);
        inner = next;
    }
    let words = words.join(" ");
    let is = |kind| inner.ids().any(|id| id == kind);
    if is(ABSENT) {
        Typed::Unknown
    } else if is(WRITE_ONLY) {
        Typed::WriteOnly(words)
    } else {
        Typed::Command(words)
    }
}

#[derive(clap::Args)]
pub struct Pagination {
    #[arg(long, default_value_t = 1)]
    pub page: u32,
    #[arg(long, default_value_t = 50)]
    pub page_size: u32,
}

impl Pagination {
    pub fn body(&self) -> Result {
        if self.page == 0 {
            return Err(usage("--page must be 1 or greater"));
        }
        if !(1..=100).contains(&self.page_size) {
            return Err(usage("--page-size must be between 1 and 100"));
        }
        Ok(json!({"page": self.page, "pageSize": self.page_size}))
    }
}

/// Reads the id of something that is numbered.
pub fn number(text: &str, name: &str) -> Result<i64> {
    let id = text.parse().ok().filter(|id| *id >= 1);
    id.ok_or_else(|| {
        usage(format!(
            "invalid {name} {text:?}: must be a positive integer"
        ))
    })
}

pub fn one_of<'a>(flag: &str, value: &'a str, choices: &[&str]) -> Result<&'a str> {
    if choices.contains(&value) {
        return Ok(value);
    }
    let choices = choices.join(", ");
    Err(usage(format!("{flag} must be one of: {choices}")))
}

/// The text of a file, or of stdin when the path is `-`.
pub fn read_file(path: &str) -> Result<String> {
    let text = if path == "-" {
        let mut text = String::new();
        io::stdin().read_to_string(&mut text).map(|_| text)
    } else {
        fs::read_to_string(path)
    };
    text.map_err(|e| usage(format!("reading {path}: {e}")))
}

pub fn read_json(path: &str) -> Result<Value> {
    serde_json::from_str(&read_file(path)?).map_err(|e| usage(format!("{path} is not JSON: {e}")))
}
