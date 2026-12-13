use super::*;
use clap::Subcommand;

#[derive(Subcommand)]
pub enum Command {
    Preview {
        #[arg(long)]
        file: String,
    },
    Rules {
        #[command(subcommand)]
        action: Rules,
    },
}
#[derive(Subcommand)]
pub enum Rules {
    List,
    Create {
        #[arg(long)]
        file: String,
    },
    Update {
        id: i64,
        #[arg(long)]
        file: String,
        #[arg(long)]
        expected_updated_at: String,
    },
    Delete {
        id: i64,
    },
    Reorder {
        #[arg(required = true)]
        ids: Vec<i64>,
    },
}
impl Command {
    pub fn run<const WRITE: bool>(
        &self,
        session: &mut Session,
        args: &Args,
        project: &str,
    ) -> Result {
        let params = [("projectId", project)];
        let base = "sdk-config/rules";
        match self {
            Self::Preview { file } => session.request(
                "sdk-config/preview",
                &params,
                Some(operations::document(file)?),
            ),
            Self::Rules {
                action: Rules::List,
            } => session.request(base, &params, None),
            Self::Rules { action } if WRITE => match action {
                Rules::Create { file } | Rules::Update { file, .. } => {
                    let mut body = operations::document(file)?;
                    if body["name"].as_str().is_none_or(|s| s.trim().is_empty())
                        || !body["conditions"].is_object()
                        || !body["settings"].is_object()
                    {
                        return Err(usage(
                            "--file must contain name, conditions and settings (use {} for all clients)",
                        ));
                    }
                    let (method, path) = if let Rules::Update {
                        id,
                        expected_updated_at,
                        ..
                    } = action
                    {
                        if *id <= 0
                            || chrono::DateTime::parse_from_rfc3339(expected_updated_at).is_err()
                        {
                            return Err(usage(
                                "use a positive rule id and the updatedAt timestamp from rules list",
                            ));
                        }
                        body["expectedUpdatedAt"] = json!(expected_updated_at);
                        ("PUT", format!("{base}/{id}"))
                    } else {
                        ("POST", base.into())
                    };
                    confirm(args, format!("Save OpAMP rule {}?", body["name"]))?;
                    session.method(method, &path, &params, Some(body))
                }
                Rules::Delete { id } if *id > 0 => {
                    confirm(args, format!("Delete OpAMP rule {id}?"))?;
                    session.method("DELETE", &format!("{base}/{id}"), &params, None)?;
                    Ok(json!({"action":"delete","id":id,"message":"Deleted the OpAMP rule."}))
                }
                Rules::Reorder { ids } if ids.iter().all(|n| *n > 0) => {
                    confirm(args, format!("Reorder OpAMP rules to {ids:?}?"))?;
                    session.method(
                        "PUT",
                        &format!("{base}/reorder"),
                        &params,
                        Some(json!({"ids":ids})),
                    )?;
                    Ok(json!({"action":"reorder","ids":ids,"message":"Reordered the OpAMP rules."}))
                }
                _ => Err(usage("expected positive rule ids")),
            },
            _ => Err(usage("use traceway-write to edit rules")),
        }
    }
}
