//! The sessions of a project, by when they started or how long they lasted.

use std::sync::Arc;

use axum::{Json, extract::State};

use crate::{
    app::App,
    controllers::filters::suggestions,
    error::{Result, validation},
    middleware::extract::Body,
    models::{
        filter::{Listing, Suggestions},
        page::Paginated,
        project::Project,
        session::{Session, SessionFilter},
    },
    monitoring,
    repositories::{
        telemetry::{
            session_recording_reasons,
            sessions::{self, Sessions},
        },
        transactional::sdk_config,
    },
};

pub(super) fn read(
    State(app): State<Arc<App>>,
    project: Project,
    Body(search): Body<SessionFilter>,
) -> Result<Json<Listing<Paginated<Session>>>> {
    let page = search.pagination.check()?;
    if search.trigger_id.len() > 64 {
        return Err(validation("Invalid trigger ID"));
    }
    let mut triggers = Vec::new();
    if !search.trigger_id.is_empty() {
        triggers.push(vec![search.trigger_id.clone()]);
    }
    if search.rule_id != 0 {
        let of_rule = triggers_of(&app, &project, search.rule_id)?;
        if of_rule.is_empty() {
            return Ok(Json(match search.suggest {
                Some(_) => Listing::Suggestions(Suggestions::default()),
                None => Listing::Rows(Paginated {
                    data: Vec::new(),
                    pagination: page.of(0),
                }),
            }));
        }
        triggers.push(of_rule);
    }

    let matching = Sessions::new(&project.id, &search, &triggers);
    if let Some(suggest) = &search.suggest {
        let range = (search.from_date, search.to_date);
        let suggestions = suggestions(&app, suggest, range, sessions::source(matching))?;
        return Ok(Json(Listing::Suggestions(suggestions)));
    }
    let db = app.view(None)?;
    let _loading = monitoring::span("loading sessions");
    let count = sessions::count(&db, &matching)?;
    let mut sessions = sessions::list(&db, &project.id, &search, matching)?;
    session_recording_reasons::attach(&db, &project.id, &mut sessions)?;
    Ok(Json(Listing::Rows(Paginated {
        data: sessions,
        pagination: page.of(count),
    })))
}

/// The triggers of an SDK config rule that can have recorded a session.
fn triggers_of(app: &App, project: &Project, rule: i64) -> Result<Vec<String>> {
    let settings = sdk_config::settings(&*app.read()?, &project.id, rule)?
        .ok_or_else(|| validation("The rule to filter by no longer exists"))?;
    let triggers = settings["triggers"].as_array().into_iter().flatten();
    Ok(triggers
        .filter_map(|trigger| trigger["id"].as_str())
        .filter(|id| !id.is_empty())
        .map(str::to_owned)
        .collect())
}
