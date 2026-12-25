use super::{Context, Project};
use crate::{
    answers::select,
    api::Api,
    args::{Pagination, number, read_file},
    error::{Failure, Kind, Result, usage},
    lists,
};
use serde_json::{Map, Value, json};

const PATH: &str = "post-mortems";

#[derive(clap::Subcommand)]
pub enum Command {
    /// List post-mortems, newest first
    List {
        #[command(flatten)]
        pagination: Pagination,
        /// Match title, content and tags
        #[arg(long)]
        search: Option<String>,
        /// Only post-mortems with this tag (repeatable, ANDed)
        #[arg(long, value_parser = lists::list)]
        tag: Vec<String>,
    },
    /// Show one post-mortem with its markdown content
    Show {
        /// Post-mortem id, from "post-mortems list"
        id: String,
    },
    /// Create a post-mortem
    Create(Fields),
    /// Update a post-mortem; only the flags you pass change
    Update {
        /// Post-mortem id, from "post-mortems list"
        id: String,
        #[command(flatten)]
        fields: Fields,
        /// updatedAt of the version the edit is based on (from post-mortems show); a newer document fails with a conflict instead of being overwritten
        #[arg(long, default_value = "", hide_default_value = true)]
        expected_updated_at: String,
        /// Remove the incident link
        #[arg(long)]
        unlink_incident: bool,
    },
}

#[derive(clap::Args)]
pub struct Fields {
    /// Post-mortem title
    #[arg(long)]
    title: Option<String>,
    /// Markdown file with the whole body, or - for stdin
    #[arg(long)]
    content_file: Option<String>,
    /// Tag (repeatable); an update replaces all tags
    #[arg(long, value_parser = lists::list)]
    tag: Vec<String>,
    /// Incident id to link
    #[arg(long)]
    incident: Option<i64>,
}

impl Fields {
    /// What was given, as the API names it.
    fn changes(&self) -> Result<Map<String, Value>> {
        let mut changes = Map::new();
        if let Some(title) = &self.title {
            changes.insert("title".into(), json!(title));
        }
        if let Some(path) = &self.content_file {
            changes.insert("contentMd".into(), json!(read_file(path)?));
        }
        if !self.tag.is_empty() {
            changes.insert("tags".into(), json!(lists::values(&self.tag)));
        }
        if let Some(incident) = self.incident.filter(|id| *id > 0) {
            changes.insert("incidentId".into(), json!(incident));
        }
        Ok(changes)
    }
}

impl Command {
    pub fn run(&self, context: &Context) -> Result {
        let binary = context.edition.binary();
        match self {
            Self::List {
                pagination,
                search,
                tag,
            } => {
                let mut project = context.project()?;
                pagination.body()?;
                let page = pagination.page.to_string();
                let size = pagination.page_size.to_string();
                let tags = lists::values(tag);
                let mut query = vec![("page", page.as_str()), ("pageSize", &size)];
                query.extend(search.iter().map(|search| ("search", search.as_str())));
                query.extend(tags.iter().map(|tag| ("tag", tag.as_str())));
                project.get(PATH, &query)
            }
            Self::Show { id } => {
                let id = number(id, "post-mortem id")?;
                context.project()?.get(&format!("{PATH}/{id}"), &[])
            }
            Self::Create(fields) => {
                let title = fields.title.as_deref().unwrap_or_default();
                if title.is_empty() {
                    return Err(usage("--title is required").hint(format!(
                        "{binary} post-mortems create --title <title> --content-file notes.md"
                    )));
                }
                let mut project = context.project()?;
                let body = fields.changes()?;
                context.confirm(&[format!("About to create post-mortem {title:?}.")])?;
                project.post(PATH, body.into())
            }
            Self::Update {
                id,
                fields,
                expected_updated_at,
                unlink_incident,
            } => {
                let id = number(id, "post-mortem id")?;
                let mut project = context.project()?;
                let mut changes = fields.changes()?;
                if *unlink_incident {
                    if changes.contains_key("incidentId") {
                        return Err(usage("pass --incident or --unlink-incident, not both"));
                    }
                    changes.insert("incidentId".into(), Value::Null);
                }
                if changes.is_empty() {
                    return Err(usage("nothing to update").hint(format!(
                        "{binary} post-mortems update <id> --title <title> | --content-file <file> --expected-updated-at <t> | --tag <tag> | --incident <id> | --unlink-incident"
                    )));
                }
                if !expected_updated_at.is_empty() {
                    changes.insert("expectedUpdatedAt".into(), json!(expected_updated_at));
                } else if changes.contains_key("contentMd") {
                    return Err(usage(
                        "--content-file replaces the whole body, so --expected-updated-at is required",
                    )
                    .hint(format!(
                        "pass the updatedAt from the '{binary} post-mortems show <id>' your revision is based on"
                    )));
                }
                context.confirm(&[format!("About to update post-mortem {id}.")])?;
                update(&mut project, id, changes)
            }
        }
    }
}

/// Changes some fields. The API takes a whole post-mortem, and refuses one that is based on another
/// revision than the last: the one just read, unless the changes name theirs.
pub fn update<A: Api>(project: &mut Project<A>, id: i64, changes: Map<String, Value>) -> Result {
    let path = format!("{PATH}/{id}");
    let mut document = project.get(&path, &[])?;
    let Some(fields) = document.as_object_mut() else {
        let message = "the server's answer is not a post-mortem";
        return Err(Failure::new(Kind::Internal, message).without_hint());
    };
    let revision = fields.get("updatedAt").cloned().unwrap_or_default();
    fields.insert("expectedUpdatedAt".into(), revision);
    fields.extend(changes);
    select(
        &mut document,
        &[
            "title",
            "contentMd",
            "tags",
            "incidentId",
            "expectedUpdatedAt",
        ],
    );
    project.put(&path, document)
}
