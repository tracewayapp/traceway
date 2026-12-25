use super::Context;
use crate::{
    args::{Pagination, number},
    error::Result,
};
use serde_json::json;

#[derive(clap::Subcommand)]
pub enum Command {
    /// List on-call pages (default: open and acknowledged)
    List {
        /// Status of the pages; active is open or acknowledged
        #[arg(long, default_value = "active", value_parser = ["active", "open", "acknowledged", "resolved"])]
        status: String,
        #[command(flatten)]
        pagination: Pagination,
    },
    /// Show one page and its delivery log
    Show {
        /// Page id, from "pages list"
        id: String,
    },
    /// Acknowledge an open page so it stops escalating
    Ack {
        /// Page id, from "pages list"
        id: String,
    },
    /// Resolve a page
    Resolve {
        /// Page id, from "pages list"
        id: String,
        /// Also archive the issue the page was opened for
        #[arg(long)]
        archive_issue: bool,
    },
}

impl Command {
    pub fn run(&self, context: &Context) -> Result {
        match self {
            Self::List { status, pagination } => {
                let mut project = context.project()?;
                let body = json!({"status": status, "pagination": pagination.body()?});
                project.post("pages", body)
            }
            Self::Show { id } => {
                let id = number(id, "page id")?;
                context.project()?.get(&format!("pages/{id}"), &[])
            }
            Self::Ack { id } => {
                let id = number(id, "page id")?;
                let mut project = context.project()?;
                context.confirm(&[format!(
                    "About to acknowledge page {id}. Escalation stops for everyone."
                )])?;
                project.post(&format!("pages/{id}/acknowledge"), json!({}))?;
                Ok(json!({
                    "action": "acknowledge",
                    "id": id,
                    "message": format!("Acknowledged page {id}."),
                }))
            }
            Self::Resolve { id, archive_issue } => {
                let id = number(id, "page id")?;
                let mut project = context.project()?;
                let also = match archive_issue {
                    true => " and archive the issue it was opened for",
                    false => "",
                };
                context.confirm(&[format!("About to resolve page {id}{also}.")])?;
                let body = json!({"archiveIssue": archive_issue});
                project.post(&format!("pages/{id}/resolve"), body)?;
                Ok(json!({
                    "action": "resolve",
                    "id": id,
                    "archivedIssue": archive_issue,
                    "message": format!("Resolved page {id}."),
                }))
            }
        }
    }
}
