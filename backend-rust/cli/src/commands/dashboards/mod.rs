mod embed;
pub mod import;

use super::{Context, Project};
use crate::{
    api::{Api, Body, Method},
    args::{number, read_file},
    error::{Failure, Kind, Result, usage},
    time,
};
pub use embed::Embed;
use serde_json::{Map, Value, json};

#[derive(clap::Subcommand)]
pub enum Command {
    /// List dashboards applied to the selected project
    List,
    /// List dashboards and project assignments across accessible organizations
    Library,
    /// Export a dashboard as importable JSON
    Export {
        /// Dashboard id, from "dashboards list"
        id: String,
    },
    /// Validate dashboard JSON locally without login or writes
    Validate {
        /// JSON request file, or - for stdin
        #[arg(long)]
        file: String,
    },
    /// Create dashboards from JSON and apply them to the selected project
    Import {
        /// JSON request file, or - for stdin
        #[arg(long)]
        file: String,
        /// create adds copies; upsert replaces dashboards matched by organization-wide name
        #[arg(long, default_value = "create")]
        mode: String,
    },
    /// Issue an expiring read-only link to a dashboard of the selected project
    ///
    /// The link opens the dashboard without a Traceway account, directly or inside an
    /// iframe, and shows only the signed view: the project, the time range and the tag
    /// filters. It works until it expires (five minutes unless an expiry is given, 90
    /// days at most) and cannot be revoked on its own; removing the dashboard from the
    /// project stops every link issued for that project. The output carries the signed
    /// token, so handle it like a credential.
    ///
    /// With no range the link shows the last 42 hours. --timeframe picks another
    /// relative window; with an expiry it is resolved each time the link is opened,
    /// without one at issuance. --from and --to pin a fixed range instead.
    ///
    /// A host application that embeds a dashboard for its own users calls the same
    /// API from its backend for every authorized viewer: see
    /// traceway://knowledge/dashboard-embedding or the traceway-write skill.
    ///
    /// Examples:
    ///   traceway-write dashboards embed 42 --tag account_id=acme --theme light --yes --output json
    ///   traceway-write dashboards embed 42 --timeframe 7d --expires-in-days 3 --yes
    #[command(verbatim_doc_comment)]
    Embed {
        /// Dashboard id, from "dashboards list"
        id: String,
        #[command(flatten)]
        link: Link,
    },
}

#[derive(clap::Args)]
pub struct Link {
    /// Relative window such as 30m, 42h or 7d, up to 731 days (default: the last 42 hours)
    #[arg(long, default_value = "", hide_default_value = true)]
    timeframe: String,
    /// Theme of the linked page: light or dark (default: dark)
    #[arg(long, default_value = "", hide_default_value = true)]
    theme: String,
    /// Limit every widget to a tag value, as key=value; repeat for several (at most 20)
    #[arg(long)]
    tag: Vec<String>,
    /// Start of a fixed range, RFC 3339 (needs --to, excludes --timeframe)
    #[arg(long, default_value = "", hide_default_value = true)]
    from: String,
    /// End of a fixed range, RFC 3339 (needs --from)
    #[arg(long, default_value = "", hide_default_value = true)]
    to: String,
    /// Expiry as an RFC 3339 timestamp, at most 90 days ahead (excludes --expires-in-days)
    #[arg(long, default_value = "", hide_default_value = true)]
    expires_at: String,
    /// Lifetime in whole days, 1 to 90 (default: five minutes)
    #[arg(long)]
    expires_in_days: Option<i64>,
}

impl Link {
    fn read(&self) -> Result<Embed> {
        let time = |flag: &str, text: &str| match text {
            "" => Ok(None),
            text => match time::parse(text) {
                Ok(time) => Ok(Some(time)),
                Err(e) => Err(usage(format!("{flag}: {e}"))),
            },
        };
        let tags: Result<Map<String, Value>> = self
            .tag
            .iter()
            .map(|tag| match tag.split_once('=') {
                Some((key, value)) => Ok((key.to_owned(), value.into())),
                None => Err(usage(format!("--tag {tag:?} must be key=value"))),
            })
            .collect();
        Ok(Embed {
            timeframe: self.timeframe.clone(),
            theme: self.theme.clone(),
            tags: tags?,
            from: time("--from", &self.from)?,
            to: time("--to", &self.to)?,
            expires_at: time("--expires-at", &self.expires_at)?,
            days: self.expires_in_days,
        })
    }
}

impl Command {
    pub fn run(&self, context: &Context) -> Result {
        match self {
            Self::List => context.project()?.get("dashboards", &[]),
            Self::Library => context.project()?.api.get("dashboards/library", &[]),
            Self::Export { id } => {
                let id = number(id, "dashboard id")?;
                context
                    .project()?
                    .get(&format!("dashboards/{id}/export"), &[])
            }
            Self::Validate { file } => {
                import::check(&import::parse(&read_file(file)?)?, "create")?;
                Ok(json!({"valid": true}))
            }
            Self::Import { file, mode } => {
                let mut project = context.project()?;
                let text = read_file(file)?;
                let data = import::parse(&text)?;
                import::check(&data, mode)?;
                let mut about = "Import dashboards into the selected project's organization and apply them to this project.".to_owned();
                if mode == "upsert" {
                    about += " Matching names (case-insensitive) replace the entire dashboard in EVERY project using it; there is no concurrent-edit check.";
                }
                context.confirm(&[about, text.trim().to_owned()])?;
                project.post("dashboards/import", json!({"mode": mode, "data": data}))
            }
            Self::Embed { id, link } => {
                let id = number(id, "dashboard id")?;
                let mut project = context.project()?;
                let embed = link.read()?;
                embed.check()?;
                context.confirm(&[format!(
                    "About to issue a read-only link to dashboard {id} of the selected project, valid {}. Anyone holding it can view the dashboard without a Traceway account, and it cannot be revoked on its own.",
                    embed.validity()
                )])?;
                let instance = project.api.url().to_owned();
                share(&mut project, id, &embed, &instance)
            }
        }
    }
}

/// Issues a link to a dashboard. The server names only the path of it.
pub fn share<A: Api>(project: &mut Project<A>, id: i64, embed: &Embed, instance: &str) -> Result {
    let path = format!("dashboards/{id}/embed-token");
    let body = Body::Json(embed.body()?);
    let mut link = project.send(Method::POST, &path, &embed.query(), body)?;
    let path = link["embedPath"].as_str().ok_or_else(|| {
        Failure::new(Kind::Server, "the server's answer has no embedPath").without_hint()
    })?;
    link["url"] = format!("{instance}{path}").into();
    Ok(link)
}
