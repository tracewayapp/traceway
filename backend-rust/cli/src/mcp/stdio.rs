//! The transport of `traceway mcp`: one JSON-RPC message a line, on stdin and stdout.
use super::*;

pub fn run(write: bool, args: &Args) -> Result<()> {
    let bin = if write { "traceway-write" } else { "traceway" };
    let refused = |e: &str| fail(4, "not_authenticated", format!("{bin} mcp: {e}"));
    let env = |k| std::env::var(k).unwrap_or_default();
    let (url, token) = (env("TRACEWAY_URL"), env("TRACEWAY_TOKEN"));
    let profile = args.profile.as_deref().filter(|p| !p.is_empty());
    let from_env = !(url.is_empty() && token.is_empty());
    if from_env && profile.is_some() {
        eprintln!("{bin} mcp: ignoring TRACEWAY_URL/TRACEWAY_TOKEN because --profile was given");
    }
    let mut server = if from_env && profile.is_none() {
        if url.is_empty() || token.is_empty() {
            return Err(refused(
                "TRACEWAY_URL and TRACEWAY_TOKEN must be set together",
            ));
        }
        if !write && token.starts_with("tww_") {
            return Err(refused(
                "TRACEWAY_TOKEN is a write token (tww_): run 'traceway-write mcp' for write access, or use a Read only token (twp_) here",
            ));
        }
        let url = url.trim_end_matches('/').to_string();
        let project = args
            .project
            .clone()
            .filter(|p| !p.is_empty())
            .unwrap_or_else(|| env("TRACEWAY_PROJECT"));
        let mut server =
            Server::bearer(url.clone(), url, token, project, write).map_err(io_error)?;
        server.auth_hint = "the TRACEWAY_TOKEN this server was started with is expired or revoked; rotate it and restart the MCP server".into();
        server
    } else {
        let profile = Session::load(write, profile)?;
        if let Some(e) = profile
            .broken()
            .map(str::to_owned)
            .or_else(|| profile.require_profile().err().map(|e| e.message))
        {
            return Err(refused(&format!(
                "not logged in ({e}): run '{bin} login --url https://<instance>' in a terminal, then reconnect this MCP server"
            )));
        }
        Server {
            base: profile.url().to_string(),
            project: project(&profile, args).unwrap_or_default(),
            access: Access::Profile(Box::new(profile)),
            write,
            auth_hint: format!(
                "run '{} login' in a terminal on the host, then reconnect this MCP server",
                if write { "traceway-write" } else { "traceway" }
            ),
            version: VERSION,
            protocol: None,
        }
    };
    let mut out = io::stdout().lock();
    for line in io::stdin().lock().lines() {
        let line = line.map_err(io_error)?;
        if line.trim().is_empty() {
            continue;
        }
        if let Some(answer) = server.line(&line) {
            out.write_all(format!("{answer}\n").as_bytes())
                .and_then(|()| out.flush())
                .map_err(io_error)?;
        }
    }
    Ok(())
}
