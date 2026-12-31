//! The transport of `traceway mcp`: one JSON-RPC message a line, on stdin and stdout.
use super::Server;
use crate::{
    VERSION,
    api::address,
    args::Args,
    commands::Context,
    edition::Edition,
    error::{Failure, Kind, Result, io_error},
    session::Session,
};
use std::{
    env,
    io::{self, BufRead, Read, Write},
};

const MAX_LINE_BYTES: usize = 4 << 20;

pub fn run(edition: Edition, args: &Args) -> Result<()> {
    let mut server = match from_environment(edition, args)? {
        Some(server) => server,
        None => from_profile(edition, args)?,
    };
    let mut input = io::stdin().lock();
    let mut out = io::stdout().lock();
    let mut buf = Vec::new();
    loop {
        buf.clear();
        let n = (&mut input)
            .take((MAX_LINE_BYTES + 1) as u64)
            .read_until(b'\n', &mut buf)
            .map_err(io_error)?;
        if n == 0 {
            break;
        }
        if buf.len() > MAX_LINE_BYTES {
            return Err(Failure::new(
                Kind::Usage,
                format!("MCP message exceeds {MAX_LINE_BYTES} bytes"),
            ));
        }
        let line = String::from_utf8(buf.clone())
            .map_err(|e| Failure::new(Kind::Usage, format!("invalid UTF-8 on stdin: {e}")))?;
        let line = line.trim_end_matches(['\r', '\n']);
        if line.trim().is_empty() {
            continue;
        }
        if let Some(answer) = server.line(line) {
            out.write_all(format!("{answer}\n").as_bytes())
                .and_then(|()| out.flush())
                .map_err(io_error)?;
        }
    }
    Ok(())
}

fn refusal(edition: Edition, reason: &str) -> Failure {
    let message = format!("{} mcp: {reason}", edition.binary());
    Failure::new(Kind::NotAuthenticated, message)
}

/// Takes the login from `TRACEWAY_URL` and `TRACEWAY_TOKEN`, unless a profile was asked for.
fn from_environment(edition: Edition, args: &Args) -> Result<Option<Server>> {
    let variable = |name| env::var(name).unwrap_or_default();
    let (url, token) = (variable("TRACEWAY_URL"), variable("TRACEWAY_TOKEN"));
    if url.is_empty() && token.is_empty() {
        return Ok(None);
    }
    if args.profile.as_ref().is_some_and(|name| !name.is_empty()) {
        eprintln!(
            "{} mcp: ignoring TRACEWAY_URL/TRACEWAY_TOKEN because --profile was given",
            edition.binary()
        );
        return Ok(None);
    }
    if url.is_empty() || token.is_empty() {
        let reason = "TRACEWAY_URL and TRACEWAY_TOKEN must be set together";
        return Err(refusal(edition, reason));
    }
    if !edition.can_write() && token.starts_with("tww_") {
        return Err(refusal(
            edition,
            "TRACEWAY_TOKEN is a write token (tww_): run 'traceway-write mcp' for write access, or use a Read only token (twp_) here",
        ));
    }
    let url = address(&url).ok_or_else(|| refusal(edition, "TRACEWAY_URL is not a valid URL"))?;
    let project = match args.project.as_deref().unwrap_or_default() {
        "" => variable("TRACEWAY_PROJECT"),
        id => id.to_owned(),
    };
    let server = Server::bearer(url.clone(), url, token, project, edition.can_write());
    Ok(Some(Server {
        auth_hint: "the TRACEWAY_TOKEN this server was started with is expired or revoked; rotate it and restart the MCP server".into(),
        ..server.map_err(io_error)?
    }))
}

fn from_profile(edition: Edition, args: &Args) -> Result<Server> {
    let binary = edition.binary();
    let session = Session::open(edition, args.profile.as_deref()).map_err(|e| {
        let reason = format!(
            "not logged in ({}): run '{binary} login --url https://<instance>' in a terminal, then reconnect this MCP server",
            e.message
        );
        refusal(edition, &reason)
    })?;
    let context = Context { edition, args };
    Ok(Server {
        base: session.url().to_owned(),
        project: context.project_id(&session),
        api: Box::new(session),
        edition,
        auth_hint: format!(
            "run '{binary} login' in a terminal on the host, then reconnect this MCP server"
        ),
        version: VERSION,
        protocol: None,
    })
}
