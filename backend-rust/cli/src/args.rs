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
use clap::{
    Arg, ArgAction, ArgMatches, CommandFactory, Parser, Subcommand, ValueEnum, builder::Resettable,
};
use clap_complete::Shell;
use serde_json::{Value, json};
use std::{ffi::OsString, fs, io, io::Read};

#[derive(Parser)]
#[command(
    args_override_self = true,
    disable_version_flag = true,
    next_help_heading = "Global Options"
)]
pub struct Args {
    /// Profile name (default: current profile, then "default")
    #[arg(long, global = true)]
    pub profile: Option<String>,
    /// Project ID (default: profile's current project)
    #[arg(long, global = true)]
    pub project: Option<String>,
    /// Output format (default: table on TTY, json otherwise)
    #[arg(short, long, global = true)]
    pub output: Option<Mode>,
    /// Comma-separated field projection (e.g. id,name)
    #[arg(long, global = true, default_value = "", hide_default_value = true)]
    pub fields: String,
    /// Skip confirmation for mutating commands
    #[arg(long, global = true)]
    pub yes: bool,
    #[command(subcommand)]
    pub command: Command,
}

#[derive(Subcommand)]
pub enum Command {
    /// Run the Traceway MCP server on stdio
    Mcp,
    /// Provision Traceway projects from a setup plan
    #[command(subcommand)]
    Setup(setup::Command),
    /// On-call pages: alerts that paged a person
    #[command(subcommand)]
    Pages(pages::Command),
    /// Traceway Cloud's AI SRE agent: status, reports, investigate an issue, turn it on or off
    #[command(subcommand)]
    Sre(sre::Command),
    /// Browser, Flutter, Android, iOS and React Native SDK remote collection configuration
    #[command(subcommand)]
    Opamp(opamp::Command),
    /// Inspect background task runs
    #[command(subcommand)]
    Tasks(records::Tasks),
    /// Inspect distributed traces across services
    #[command(subcommand)]
    Traces(records::Traces),
    /// Inspect AI / LLM traces
    #[command(subcommand)]
    AiTraces(records::AiTraces),
    /// Inspect user sessions
    #[command(subcommand)]
    Sessions(records::Sessions),
    /// Inspect organization dashboards applied to the selected project
    #[command(subcommand)]
    Dashboards(dashboards::Command),
    /// Incident post-mortem documents
    #[command(subcommand)]
    PostMortems(post_mortems::Command),
    #[command(flatten)]
    Operation(operations::Invocation),
    /// Authenticate against a Traceway instance and store the token
    ///
    /// By default this starts a browser device-login flow: the CLI prints a URL
    /// and a short code, you approve in your browser, and the CLI receives a token.
    /// Use --password for email/password login, or --token to store a personal
    /// access token.
    #[command(verbatim_doc_comment)]
    Login(Login),
    /// Remove a profile's stored credentials
    Logout,
    /// Print the traceway CLI version
    Version,
    /// Generate the autocompletion script for the specified shell
    #[command(arg_required_else_help = true)]
    Completion {
        /// The shell to complete in
        shell: Shell,
    },
    /// Manage stored Traceway profiles
    #[command(subcommand)]
    Profiles(profiles::Command),
    /// Members of an organization
    #[command(subcommand)]
    OrganizationMembers(access::Members),
    /// List and switch projects
    #[command(subcommand)]
    Projects(profiles::Projects),
    /// Create and list your read-only personal access tokens
    #[command(subcommand)]
    Tokens(access::Tokens),
    /// Query exception groups and occurrences
    #[command(subcommand)]
    Exceptions(exceptions::Command),
    /// Query log records
    #[command(subcommand)]
    Logs(logs::Command),
    /// Query metric time series
    #[command(subcommand)]
    Metrics(metrics::Command),
    /// Query HTTP endpoint performance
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
    let version = Arg::new("version")
        .short('v')
        .long("version")
        .action(ArgAction::Version)
        .help("Print the version")
        .help_heading(Resettable::Reset);
    let root = Args::command()
        .name(name)
        .bin_name(name)
        .version(crate::VERSION)
        .about(edition.about())
        .arg(version)
        .mut_subcommand("mcp", |mcp| mcp.long_about(mcp_help(name)));
    let mut command = operations::register(root, edition);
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

fn mcp_help(binary: &str) -> String {
    format!(
        "Serve the Traceway MCP server over stdio for MCP clients like Claude Code:

  claude mcp add {binary} -- {binary} mcp

Credentials come from the CLI session (run \"{binary} login\" first) and the
default project from \"{binary} projects use\". Both can be overridden per call
via each tool's project_id parameter.

Headless environments can skip the CLI session entirely by setting
TRACEWAY_URL and TRACEWAY_TOKEN (a personal access token or JWT), plus an
optional TRACEWAY_PROJECT default project id."
    )
}

/// A command without the hidden ones below it, which completion scripts would offer.
fn visible(command: &clap::Command) -> clap::Command {
    let inner = command
        .get_subcommands()
        .filter(|inner| !inner.is_hide_set());
    let copy = clap::Command::new(command.get_name().to_owned())
        .about(command.get_about().cloned().unwrap_or_default())
        .disable_version_flag(true)
        .args(command.get_arguments())
        .subcommands(inner.map(visible));
    match command.get_version() {
        Some(version) => copy.version(version.to_owned()),
        None => copy,
    }
}

/// The script that completes the commands of an edition in a shell.
pub fn completion(edition: Edition, shell: Shell) -> String {
    let mut script = vec![];
    clap_complete::generate(
        shell,
        &mut visible(&command(edition)),
        edition.binary(),
        &mut script,
    );
    String::from_utf8_lossy(&script).into_owned()
}

/// What is wrong with a command line that clap refused, without the usage it adds.
pub fn problem(error: &clap::Error) -> String {
    let text = error.to_string();
    let text = text.strip_prefix("error: ").unwrap_or(&text);
    let paragraphs = text.split("\n\n").take_while(|part| {
        !part.starts_with("Usage:") && !part.starts_with("For more information")
    });
    let lines = paragraphs.map(|part| part.split_whitespace().collect::<Vec<_>>().join(" "));
    lines.collect::<Vec<_>>().join("; ")
}

/// The command a refused command line names, as its words, and the output it asks for.
pub fn refused(root: &clap::Command, typed: &[OsString]) -> (String, Option<Mode>) {
    let typed: Vec<_> = typed
        .iter()
        .skip(1)
        .filter_map(|word| word.to_str())
        .collect();
    let mut words = vec![];
    let mut command = root;
    for word in &typed {
        if let Some(inner) = command.find_subcommand(word) {
            words.push(*word);
            command = inner;
        }
    }
    let mut modes = typed.iter().enumerate().filter_map(|(n, word)| {
        let value = word.strip_prefix("--output").or(word.strip_prefix("-o"))?;
        let value = match value {
            "" => typed.get(n + 1)?,
            value => value.strip_prefix('=').unwrap_or(value),
        };
        Mode::from_str(value, false).ok()
    });
    (words.join(" "), modes.next_back())
}

/// The command that was typed, as its words.
pub enum Typed {
    Command(String),
    WriteOnly(String),
    /// A command that this edition does not have.
    Unknown(String),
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
        Typed::Unknown(words)
    } else if is(WRITE_ONLY) {
        Typed::WriteOnly(words)
    } else {
        Typed::Command(words)
    }
}

#[derive(clap::Args)]
pub struct Pagination {
    /// Page number (1-indexed)
    #[arg(long, default_value_t = 1)]
    pub page: u32,
    /// Page size (max records per response)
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

const MAX_FILE_BYTES: u64 = 10 << 20;

/// The text of a file, or of stdin when the path is `-`.
pub fn read_file(path: &str) -> Result<String> {
    let mut buf = Vec::new();
    let read = if path == "-" {
        io::stdin().take(MAX_FILE_BYTES + 1).read_to_end(&mut buf)
    } else {
        fs::File::open(path).and_then(|file| file.take(MAX_FILE_BYTES + 1).read_to_end(&mut buf))
    };
    read.map_err(|e| usage(format!("reading {path}: {e}")))?;
    if buf.len() as u64 > MAX_FILE_BYTES {
        return Err(usage(format!(
            "reading {path}: file exceeds {MAX_FILE_BYTES} bytes"
        )));
    }
    String::from_utf8(buf).map_err(|e| usage(format!("reading {path}: {e}")))
}

pub fn read_json(path: &str) -> Result<Value> {
    serde_json::from_str(&read_file(path)?).map_err(|e| usage(format!("{path} is not JSON: {e}")))
}

#[cfg(test)]
mod tests {
    use super::*;

    const EDITIONS: [Edition; 2] = [Edition::Read, Edition::Write];

    /// Collects what a command and those below it have that `--help` does not explain.
    fn unexplained(command: &clap::Command, path: &str, found: &mut Vec<String>) {
        if command
            .get_arguments()
            .any(|arg| [WRITE_ONLY, ABSENT].contains(&arg.get_id().as_str()))
        {
            return;
        }
        if command.get_about().is_none() {
            found.push(path.to_owned());
        }
        for argument in command.get_arguments() {
            if argument.get_help().or(argument.get_long_help()).is_none() {
                found.push(format!("{path} {argument}"));
            }
        }
        for inner in command.get_subcommands() {
            unexplained(inner, &format!("{path} {}", inner.get_name()), found);
        }
    }

    #[test]
    fn help_explains_everything() {
        for edition in EDITIONS {
            let mut found = vec![];
            unexplained(&command(edition), edition.binary(), &mut found);
            assert_eq!(found, [""; 0]);
        }
    }

    #[test]
    fn is_a_valid_command_line() {
        for edition in EDITIONS {
            command(edition).debug_assert();
        }
    }

    #[test]
    fn completes_every_shell() {
        for edition in EDITIONS {
            for shell in Shell::value_variants() {
                let script = completion(edition, *shell);
                assert!(script.contains("post-mortems"), "{shell}");
                assert_eq!(script.contains("mark-slow"), edition.can_write(), "{shell}");
            }
        }
    }

    #[test]
    fn the_last_value_wins() {
        let typed = [
            "traceway", "pages", "list", "--page", "2", "--page", "3", "--yes", "--yes",
        ];
        let matches = command(Edition::Read).try_get_matches_from(typed).unwrap();
        let (_, pages) = matches.subcommand().unwrap();
        let (_, list) = pages.subcommand().unwrap();
        assert_eq!(list.get_one::<u32>("page"), Some(&3));
    }

    #[test]
    fn names_what_is_wrong() {
        for (typed, words, table, expected) in [
            (
                "pages list --status zz -o table",
                "pages list",
                true,
                "invalid value 'zz' for '--status <STATUS>' [possible values: active, open, acknowledged, resolved]",
            ),
            (
                "--output=table version -o xml",
                "version",
                true,
                "invalid value 'xml' for '--output <OUTPUT>' [possible values: json, yaml, table]; tip: a similar value exists: 'yaml'",
            ),
            (
                "version extra",
                "version",
                false,
                "unexpected argument 'extra' found",
            ),
            (
                "pages list --pag 2",
                "pages list",
                false,
                "unexpected argument '--pag' found; tip: a similar argument exists: '--page'",
            ),
            (
                "pages show",
                "pages show",
                false,
                "the following required arguments were not provided: <ID>",
            ),
            ("frob", "", false, "unrecognized subcommand 'frob'"),
        ] {
            let typed: Vec<OsString> = ["traceway"]
                .into_iter()
                .chain(typed.split(' '))
                .map(OsString::from)
                .collect();
            let mut root = command(Edition::Read);
            let error = root.try_get_matches_from_mut(&typed).unwrap_err();
            assert_eq!(problem(&error), expected);
            let (found, mode) = refused(&root, &typed);
            assert_eq!(found, words);
            assert_eq!(mode == Some(Mode::Table), table, "{typed:?}");
        }
    }
}
