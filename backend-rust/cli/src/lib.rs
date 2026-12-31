//! The command line client of Traceway, which is an MCP server too.
//!
//! There are two editions in one crate: `traceway` reads, and `traceway-write` changes things as
//! well.
mod answers;
mod api;
mod args;
mod commands;
mod edition;
mod error;
mod lists;
pub mod mcp;
mod output;
pub mod plan;
mod profiles;
mod session;
mod tables;
mod time;

use args::{Args, Typed};
use clap::{FromArgMatches, error::ErrorKind};
use commands::Context;
pub use edition::Edition;
use error::{Failure, Hint, Kind};
use output::Mode;
use std::{io::Write, process::exit};

const VERSION: &str = match option_env!("TRACEWAY_VERSION") {
    Some(version) => version,
    None => "dev",
};

pub fn run(edition: Edition) {
    let typed: Vec<_> = std::env::args_os().collect();
    let mut root = args::command(edition);
    let matches = root
        .try_get_matches_from_mut(&typed)
        .unwrap_or_else(|e| match e.kind() {
            ErrorKind::DisplayVersion => {
                println!("{} version {VERSION}", edition.binary());
                exit(0)
            }
            ErrorKind::DisplayHelp => e.exit(),
            // A group of commands alone asks what it has.
            ErrorKind::DisplayHelpOnMissingArgumentOrSubcommand => {
                let _ = write!(std::io::stdout(), "{e}");
                exit(0)
            }
            _ => {
                let (words, mode) = args::refused(&root, &typed);
                quit(&misused(edition, args::problem(&e), &words), mode)
            }
        });
    let mode = matches.get_one("output").copied();
    let words = match args::typed(&matches) {
        Typed::Command(words) => words,
        Typed::Unknown(words) => {
            let message = format!("{} has no command '{words}'", edition.binary());
            quit(&misused(edition, message, ""), mode)
        }
        Typed::WriteOnly(words) => {
            let failure = Failure::new(
                Kind::WriteRequired,
                format!("'{words}' changes data, and this traceway CLI is read-only"),
            )
            .hint("install the separate traceway-write CLI (install.sh --write), log in with it, and ask an organization admin to turn on Settings > Agent Access");
            quit(&failure, mode)
        }
    };
    let args = Args::from_arg_matches(&matches).unwrap_or_else(|e| e.exit());
    if matches!(args.command, args::Command::Mcp) {
        if let Err(e) = mcp::stdio::run(edition, &args) {
            eprintln!("{}", e.message);
            exit(e.kind.exit_code());
        }
        return;
    }
    let context = Context {
        edition,
        args: &args,
    };
    match commands::run(&context) {
        Ok(answer) => output::print(&context, answer),
        Err(mut failure) => {
            if let Some(partial) = failure.partial.take() {
                output::print(&context, *partial);
            }
            if failure.hint == Hint::Usual {
                failure.hint = Hint::Say(usual_hint(&context, failure.kind, &words));
            }
            quit(&failure, args.output)
        }
    }
}

fn usual_hint(context: &Context, kind: Kind, command: &str) -> String {
    let binary = context.edition.binary();
    match (kind, context.args.profile.as_deref()) {
        (Kind::TokenExpired, Some(profile)) if !profile.is_empty() => {
            format!("{binary} login --profile {profile}")
        }
        (Kind::TokenExpired | Kind::NotAuthenticated, _) => format!("{binary} login"),
        (Kind::NoProfile, _) => format!("{binary} profiles list"),
        (Kind::NoProject, _) => {
            format!("{binary} projects use <project-id> (or pass --project)")
        }
        _ => help_of(context.edition, command),
    }
}

fn help_of(edition: Edition, command: &str) -> String {
    let binary = edition.binary();
    match command {
        "" => format!("{binary} --help"),
        command => format!("{binary} {command} --help"),
    }
}

/// A command line that makes no sense.
fn misused(edition: Edition, message: String, command: &str) -> Failure {
    error::usage(message).hint(help_of(edition, command))
}

fn quit(failure: &Failure, mode: Option<Mode>) -> ! {
    output::fail(failure, mode);
    exit(failure.kind.exit_code())
}
