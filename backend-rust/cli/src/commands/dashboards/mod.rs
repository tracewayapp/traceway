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
    List,
    Library,
    Export {
        id: String,
    },
    Validate {
        #[arg(long)]
        file: String,
    },
    Import {
        #[arg(long)]
        file: String,
        #[arg(long, default_value = "create")]
        mode: String,
    },
    Embed {
        id: String,
        #[command(flatten)]
        link: Link,
    },
}

#[derive(clap::Args)]
pub struct Link {
    #[arg(long, default_value = "")]
    timeframe: String,
    #[arg(long, default_value = "")]
    theme: String,
    #[arg(long)]
    tag: Vec<String>,
    #[arg(long, default_value = "")]
    from: String,
    #[arg(long, default_value = "")]
    to: String,
    #[arg(long, default_value = "")]
    expires_at: String,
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
