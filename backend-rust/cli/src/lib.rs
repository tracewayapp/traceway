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
use std::process::exit;

const VERSION: &str = "dev";
/// The exit code for a command line that makes no sense.
const USAGE: i32 = 2;

pub fn run(edition: Edition) {
    let mut typed: Vec<_> = std::env::args_os().collect();
    if typed.get(1).is_some_and(|flag| flag == "-v") {
        typed[1] = "--version".into();
    }
    let matches = args::command(edition)
        .try_get_matches_from(typed)
        .unwrap_or_else(|e| match e.kind() {
            ErrorKind::DisplayVersion => {
                println!("{} version {VERSION}", edition.binary());
                exit(0)
            }
            ErrorKind::DisplayHelp => e.exit(),
            _ => {
                if output::debugging() {
                    eprintln!("debug: {e}");
                }
                exit(USAGE)
            }
        });
    let words = match args::typed(&matches) {
        Typed::Command(words) => words,
        Typed::Unknown => exit(USAGE),
        Typed::WriteOnly(words) => {
            let failure = Failure::new(
                Kind::WriteRequired,
                format!("'{words}' changes data, and this traceway CLI is read-only"),
            )
            .hint("install the separate traceway-write CLI (install.sh --write), log in with it, and ask an organization admin to turn on Settings > Agent Access");
            quit(&failure, matches.get_one("output").copied())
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
        _ => format!("{binary} {command} --help"),
    }
}

fn quit(failure: &Failure, mode: Option<Mode>) -> ! {
    output::fail(failure, mode);
    exit(failure.kind.exit_code())
}
