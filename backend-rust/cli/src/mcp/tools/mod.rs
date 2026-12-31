//! The tools: what each one asks of the server's API.
mod arguments;
mod changes;
mod reads;

use super::{Server, catalog};
use crate::{
    answers,
    api::Api,
    commands::{Project, operations::Request, sre::Tool as Sre},
    error::{Failure, Kind, Result, usage},
};
use arguments::Arguments;
use serde_json::{Value, json};

/// The API with the project that a call is about.
type Scoped<'a> = Project<&'a mut (dyn Api + Send + 'static)>;

/// What a tool answers, or nothing when there is no such tool.
type Answer = Result<Option<Value>>;

impl Server {
    pub(super) fn tool(&mut self, name: &str, arguments: &Value) -> Result {
        let arguments = Arguments::new(arguments);
        let project = match arguments.text("project_id") {
            "" => self.project.clone(),
            id => id.to_owned(),
        };
        let chosen = !project.is_empty();
        let no_project = format!(
            "no project selected. Hint: pass project_id (find ids with list_projects) or set a default with '{} projects use <id>' on the host",
            self.edition.binary()
        );
        let need_project = || match chosen {
            true => Ok(()),
            false => Err(Failure::new(Kind::NoProject, no_project)),
        };
        let mut scoped = Project {
            api: self.api.as_mut(),
            id: project,
        };

        if let Some(answer) = unscoped(name, &arguments, &mut scoped)? {
            return Ok(answer);
        }
        if let Some(tool) = Sre::read(name, arguments.all())? {
            need_project()?;
            return tool.run(&mut scoped);
        }
        if let Some(operation) = catalog::operation(name) {
            let request = Request::of_tool(operation, arguments.all())?;
            if request.needs_project() {
                need_project()?;
            }
            request.check()?;
            return request.send(&mut scoped.api, &scoped.id);
        }
        need_project()?;
        if let Some(answer) = reads::run(name, &arguments, &mut scoped)? {
            return Ok(answer);
        }
        if !self.edition.can_write() {
            return Err(usage(format!("unknown tool {name:?}")));
        }
        let answer = changes::run(name, &arguments, &mut scoped, &self.base)?;
        answer.ok_or_else(|| usage(format!("unknown tool {name:?}")))
    }
}

/// The tools that work without a project.
fn unscoped(name: &str, arguments: &Arguments, scoped: &mut Scoped) -> Answer {
    let api = &mut scoped.api;
    let answer = match name {
        "list_projects" => {
            let mut projects = api.get("projects", &[])?;
            answers::projects(&mut projects, &["id", "name"]);
            let mut answer = json!({"projects": projects});
            if !scoped.id.is_empty() {
                answer["defaultProjectId"] = json!(scoped.id);
            }
            answer
        }
        "list_organization_members" => {
            let id = arguments.id("organization_id")?;
            json!({"data": api.get(&format!("organizations/{id}/members"), &[])?})
        }
        "list_personal_access_tokens" => {
            json!({"data": api.get("personal-access-tokens", &[])?})
        }
        "dashboard_library" => api.get("dashboards/library", &[])?,
        "get_trace" => {
            let path = format!("distributed-traces/{}", arguments.record_id()?);
            api.post(&path, &[], reads::recorded_at(arguments)?)?
        }
        _ => return Ok(None),
    };
    Ok(Some(answer))
}
