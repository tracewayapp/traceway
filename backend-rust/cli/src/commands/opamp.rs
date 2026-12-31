//! The rules that tell the browser and mobile SDKs what to collect, which they poll over OpAMP.
use super::Context;
use crate::{
    args::{number, read_json},
    error::{Result, io_error, usage},
    time,
};
use serde::{Deserialize, Serialize};
use serde_json::{Map, Value, json};

const PATH: &str = "sdk-config/rules";

#[derive(clap::Subcommand)]
pub enum Command {
    /// Preview saved rules for client attributes, including plan limits; does not write
    Preview {
        /// JSON request file, or - for stdin
        #[arg(long)]
        file: String,
    },
    /// Ordered remote collection rules; later matching rules win
    #[command(subcommand)]
    Rules(Rules),
}

#[derive(clap::Subcommand)]
pub enum Rules {
    /// List rules with their settings, conditions and updatedAt
    List,
    /// Create a rule from a complete document: name, enabled, conditions and settings
    Create {
        /// JSON request file, or - for stdin
        #[arg(long)]
        file: String,
    },
    /// Save a complete rule: name, enabled, conditions and settings
    Update {
        /// Rule id, from "opamp rules list"
        id: String,
        /// JSON request file, or - for stdin
        #[arg(long)]
        file: String,
        /// updatedAt from rules list; stale edits fail with 409
        #[arg(long)]
        expected_updated_at: String,
    },
    /// Delete a rule; earlier rules and SDK defaults take over
    Delete {
        /// Rule id, from "opamp rules list"
        id: String,
    },
    /// Set every rule's evaluation order; list every id exactly once
    Reorder {
        /// Rule ids, the first to be evaluated first
        #[arg(required = true)]
        ids: Vec<String>,
    },
}

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields, rename_all = "camelCase")]
pub struct Rule {
    name: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    enabled: Option<bool>,
    conditions: Map<String, Value>,
    settings: Map<String, Value>,
    #[serde(skip_serializing_if = "Option::is_none")]
    expected_updated_at: Option<String>,
}

impl Rule {
    pub fn read(document: Value) -> Result<Self> {
        let rule: Self =
            serde_json::from_value(document).map_err(|e| usage(format!("invalid rule: {e}")))?;
        if rule.name.trim().is_empty() {
            return Err(usage("the rule needs a name"));
        }
        Ok(rule)
    }

    /// The request that replaces a rule, unless that changed since `revision`.
    pub fn based_on(&mut self, revision: &str) -> Result {
        time::parse(revision).map_err(|e| {
            usage(format!(
                "the revision must be the updatedAt of the listed rule: {e}"
            ))
        })?;
        self.expected_updated_at = Some(revision.to_owned());
        self.body()
    }

    pub fn body(&self) -> Result {
        serde_json::to_value(self).map_err(io_error)
    }
}

impl Command {
    pub fn run(&self, context: &Context) -> Result {
        match self {
            Self::Preview { file } => {
                let mut project = context.project()?;
                project.post("sdk-config/preview", read_json(file)?)
            }
            Self::Rules(rules) => rules.run(context),
        }
    }
}

impl Rules {
    fn run(&self, context: &Context) -> Result {
        match self {
            Self::List => context.project()?.get(PATH, &[]),
            Self::Create { file } => {
                let mut project = context.project()?;
                let rule = Rule::read(read_json(file)?)?;
                let body = rule.body()?;
                let about = format!(
                    "About to create OpAMP rule {:?}. Settings affect matching clients at their next poll.",
                    rule.name
                );
                context.confirm(&[about, body.to_string()])?;
                project.post(PATH, body)
            }
            Self::Update {
                id,
                file,
                expected_updated_at,
            } => {
                let mut project = context.project()?;
                let mut rule = Rule::read(read_json(file)?)?;
                let id = number(id, "rule id")?;
                let body = rule.based_on(expected_updated_at)?;
                let about = format!(
                    "About to update OpAMP rule {:?} (id {id}). Settings affect matching clients at their next poll.",
                    rule.name
                );
                context.confirm(&[about, body.to_string()])?;
                project.put(&format!("{PATH}/{id}"), body)
            }
            Self::Delete { id } => {
                let id = number(id, "rule id")?;
                let mut project = context.project()?;
                context.confirm(&[format!(
                    "About to delete OpAMP rule {id}. Earlier rules and SDK defaults take over."
                )])?;
                project.delete(&format!("{PATH}/{id}"))?;
                Ok(json!({"action": "delete", "id": id, "message": "Deleted the OpAMP rule."}))
            }
            Self::Reorder { ids } => {
                let ids = ids.iter().map(|id| number(id, "rule id"));
                let ids = ids.collect::<Result<Vec<_>>>()?;
                let mut project = context.project()?;
                let order: Vec<_> = ids.iter().map(ToString::to_string).collect();
                let order = order.join(" ");
                context.confirm(&[format!(
                    "About to reorder OpAMP rules to [{order}]. Later matching rules win."
                )])?;
                project.put(&format!("{PATH}/reorder"), json!({"ids": ids}))?;
                Ok(
                    json!({"action": "reorder", "ids": ids, "message": "Reordered the OpAMP rules."}),
                )
            }
        }
    }
}
