//! On-call schedules: the calendar of a team, who is on call now, and who stands in for whom.

use std::{collections::BTreeMap, sync::Arc};

use axum::{
    Json, Router,
    extract::{Path, State},
    http::StatusCode,
    routing::{delete, get, post},
};
use chrono::{DateTime, TimeDelta, Utc};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

use crate::{
    Connection,
    app::App,
    error::{Result, err, internal, validation},
    json::{canonical, object_or_default},
    middleware::{
        auth::Identity,
        endpoint::{Role, allow},
        extract::{Body, Query},
    },
    models::{
        oncall_schedule::{Override, Schedule},
        organization::{OrgRole, Person},
        project::Project,
    },
    oncall::{
        self, Named, is_member,
        rotation::{self, Definition, Resolved},
    },
    repositories::transactional::{
        oncall_overrides,
        oncall_schedules::{self, Settings},
        organizations, teams,
    },
    time::{date, now, stamp},
};

const MAX_TIMELINE: TimeDelta = TimeDelta::days(62);
const MAX_OVERRIDE: TimeDelta = TimeDelta::days(30);
/// How far ahead the overview looks for who is next.
const AHEAD: TimeDelta = TimeDelta::days(35);

pub fn routes() -> Router<Arc<App>> {
    use Role::{Admin, Member, Project};
    const SCHEDULES: &str = "/api/organizations/{organizationId}/schedules";
    let path = |rest: &str| format!("{SCHEDULES}/{{scheduleId}}{rest}");
    Router::new()
        .route(
            "/api/oncall/current",
            get(allow(Project, on_call_for_project).agents_read()),
        )
        .route(
            "/api/organizations/{organizationId}/oncall/now",
            get(allow(Member, on_call_now).agents_read()),
        )
        .route(
            SCHEDULES,
            get(allow(Member, list).agents_read()).post(allow(Admin, create).agents_write()),
        )
        .route(
            &path(""),
            get(allow(Member, show).agents_read())
                .put(allow(Admin, update).agents_write())
                .delete(allow(Admin, remove).agents_write()),
        )
        .route(
            &path("/timeline"),
            get(allow(Member, timeline).agents_read()),
        )
        .route(
            &path("/overrides"),
            post(allow(Member, add_override).agents_write()),
        )
        .route(
            &path("/overrides/{overrideId}"),
            delete(allow(Member, remove_override).agents_write()),
        )
}

fn find(db: &Connection, org: i64, id: i64) -> Result<Schedule> {
    oncall_schedules::find(db, org, id)?.ok_or_else(|| err(404, "Schedule not found"))
}

fn find_override(db: &Connection, schedule: i64, id: i64) -> Result<Override> {
    oncall_overrides::find(db, schedule, id)?.ok_or_else(|| err(404, "Override not found"))
}

#[derive(Clone, Serialize)]
#[serde(rename_all = "camelCase")]
struct OnCall {
    user_id: i64,
    #[serde(flatten)]
    person: Person,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct ScheduleNow {
    id: i64,
    name: String,
    oncall: Vec<OnCall>,
    until: Option<DateTime<Utc>>,
    next_up: Option<OnCall>,
    next_at: Option<DateTime<Utc>>,
}

fn schedules_now(db: &Connection, org: i64, team: i64) -> Result<Vec<ScheduleNow>> {
    let people = organizations::people(db, org)?;
    let describe = |user_id: i64| {
        let person = people.get(&user_id)?.clone();
        Some(OnCall { user_id, person })
    };
    let now = Utc::now();
    let mut schedules = vec![];
    for schedule in oncall_schedules::list(db, org, Some(team))? {
        let shifts = schedule.resolve(db, now, now + AHEAD)?.shifts;
        let current = shifts.first().filter(|shift| shift.start == now);
        let next = shifts.iter().find(|shift| shift.start > now);
        let next = next.and_then(|shift| Some((describe(shift.user_id)?, shift.start)));
        let (next_up, next_at) = next.unzip();
        schedules.push(ScheduleNow {
            id: schedule.id,
            name: schedule.name,
            oncall: current
                .and_then(|shift| describe(shift.user_id))
                .into_iter()
                .collect(),
            until: current.map(|shift| shift.end),
            next_up,
            next_at,
        });
    }
    Ok(schedules)
}

fn on_call_now(State(app): State<Arc<App>>, Path(org): Path<i64>) -> Result<Json<Value>> {
    let db = app.read()?;
    let mut teams = vec![];
    for team in teams::summaries(&db, org)? {
        let schedules = schedules_now(&db, org, team.team.id)?;
        teams.push(json!({"team": team, "schedules": schedules}));
    }
    Ok(Json(json!({"teams": teams})))
}

fn on_call_for_project(State(app): State<Arc<App>>, project: Project) -> Result<Json<Value>> {
    let db = app.read()?;
    let team = teams::owning(&db, &project.id)?;
    let schedules = match &team {
        Some(team) => schedules_now(&db, project.org, team.id)?,
        None => vec![],
    };
    let names: Vec<_> = schedules
        .iter()
        .map(|schedule| json!({"id": schedule.id, "name": schedule.name}))
        .collect();
    let mut on_call: Vec<OnCall> = vec![];
    for person in schedules.into_iter().flat_map(|schedule| schedule.oncall) {
        if !on_call.iter().any(|known| known.user_id == person.user_id) {
            on_call.push(person);
        }
    }
    Ok(Json(
        json!({"team": team, "schedules": names, "oncall": on_call}),
    ))
}

fn list(State(app): State<Arc<App>>, Path(org): Path<i64>) -> Result<Json<Value>> {
    let schedules = oncall_schedules::list(&*app.read()?, org, None)?;
    Ok(Json(json!({"schedules": schedules})))
}

fn show(State(app): State<Arc<App>>, Path((org, id)): Path<(i64, i64)>) -> Result<Json<Value>> {
    let db = app.read()?;
    let schedule = find(&db, org, id)?;
    let overrides = oncall_overrides::list(&db, id)?;
    Ok(Json(json!({"schedule": schedule, "overrides": overrides})))
}

fn timeline(
    State(app): State<Arc<App>>,
    Path((org, id)): Path<(i64, i64)>,
    query: Query,
) -> Result<Json<Value>> {
    let db = app.read()?;
    let schedule = find(&db, org, id)?;
    let (from, to) = (date(query.text("from"))?, date(query.text("to"))?);
    if to <= from || to - from > MAX_TIMELINE {
        return Err(err(400, "The timeline range can span at most 62 days"));
    }
    let Resolved { layers, shifts } = schedule.resolve(&db, from, to)?;
    let people = organizations::people(&db, org)?;
    let shown = layers.iter().flat_map(|layer| &layer.shifts).chain(&shifts);
    // Somebody who left the organization has no name, but still a shift.
    let users: BTreeMap<_, _> = shown
        .map(|shift| (shift.user_id, people.get(&shift.user_id)))
        .collect();
    Ok(Json(json!({
        "schedule": {
            "id": id,
            "name": schedule.name,
            "teamId": schedule.team_id,
            "timezone": schedule.timezone,
        },
        "from": from,
        "to": to,
        "layers": layers,
        "final": shifts,
        "users": users,
    })))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Edit {
    #[serde(default)]
    name: String,
    #[serde(default)]
    description: String,
    #[serde(default)]
    team_id: i64,
    /// The organization's when it is left out.
    #[serde(default)]
    timezone: String,
    #[serde(default)]
    definition: Value,
}

impl Edit {
    /// Returns the timezone and the document to store.
    fn checked(&self, db: &Connection, org: i64, id: Option<i64>) -> Result<(String, String)> {
        Named::Schedule.check(db, org, id, &self.name)?;
        let team = teams::exists(db, org, self.team_id)?;
        if !team {
            return Err(validation(
                "The schedule must belong to a team in this organization.",
            ));
        }
        let mut timezone = self.timezone.clone();
        if timezone.is_empty() {
            let of_organization = organizations::timezone(db, org)?;
            timezone = of_organization
                .filter(|timezone| !timezone.is_empty())
                .unwrap_or_else(|| "UTC".into());
        }
        rotation::timezone(&timezone)?;
        let mut definition: Definition = object_or_default(&self.definition)
            .map_err(|_| validation("The schedule definition is not valid JSON."))?;
        definition.check(db, org)?;
        Ok((timezone, canonical(&definition).map_err(internal)?))
    }
}

fn create(
    State(app): State<Arc<App>>,
    user: Identity,
    Path(org): Path<i64>,
    Body(input): Body<Edit>,
) -> Result<(StatusCode, Json<Schedule>)> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    organizations::lock(&tx, org)?;
    let (timezone, definition) = input.checked(&tx, org, None)?;
    let settings = Settings {
        team: input.team_id,
        name: &input.name,
        description: &input.description,
        timezone: &timezone,
        definition: &definition,
    };
    let id = oncall_schedules::insert(&tx, org, &settings, user.id, &now())?;
    let schedule = find(&tx, org, id)?;
    tx.commit()?;
    Ok((StatusCode::CREATED, Json(schedule)))
}

fn update(
    State(app): State<Arc<App>>,
    Path((org, id)): Path<(i64, i64)>,
    Body(input): Body<Edit>,
) -> Result<Json<Schedule>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    organizations::lock(&tx, org)?;
    find(&tx, org, id)?;
    let (timezone, definition) = input.checked(&tx, org, Some(id))?;
    let settings = Settings {
        team: input.team_id,
        name: &input.name,
        description: &input.description,
        timezone: &timezone,
        definition: &definition,
    };
    oncall_schedules::update(&tx, id, &settings, &now())?;
    let schedule = find(&tx, org, id)?;
    tx.commit()?;
    Ok(Json(schedule))
}

fn remove(State(app): State<Arc<App>>, Path((org, id)): Path<(i64, i64)>) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    organizations::lock(&tx, org)?;
    find(&tx, org, id)?;
    oncall::check_unused(&tx, org, "schedule", &[id], "This schedule is used by")?;
    oncall_schedules::delete(&tx, id)?;
    tx.commit()?;
    Ok(Json(json!({"message": "Schedule deleted"})))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct NewOverride {
    #[serde(default)]
    user_id: i64,
    start_at: DateTime<Utc>,
    end_at: DateTime<Utc>,
}

fn add_override(
    State(app): State<Arc<App>>,
    user: Identity,
    Path((org, schedule)): Path<(i64, i64)>,
    Body(input): Body<NewOverride>,
) -> Result<(StatusCode, Json<Override>)> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    organizations::lock(&tx, org)?;
    find(&tx, org, schedule)?;
    let (start, end) = (input.start_at, input.end_at);
    if end <= start {
        return Err(validation("The override must end after it starts."));
    }
    if end - start > MAX_OVERRIDE {
        return Err(validation("An override can last at most 30 days."));
    }
    if !is_member(&tx, org, input.user_id)? {
        return Err(validation(
            "The covering user must be a member of the organization.",
        ));
    }
    let range = (stamp(start), stamp(end));
    let id = oncall_overrides::insert(
        &tx,
        schedule,
        input.user_id,
        (&range.0, &range.1),
        user.id,
        &now(),
    )?;
    let created = find_override(&tx, schedule, id)?;
    tx.commit()?;
    Ok((StatusCode::CREATED, Json(created)))
}

fn remove_override(
    State(app): State<Arc<App>>,
    user: Identity,
    Path((org, schedule, id)): Path<(i64, i64, i64)>,
) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    organizations::lock(&tx, org)?;
    find(&tx, org, schedule)?;
    let found = find_override(&tx, schedule, id)?;
    let own = found.user_id == user.id || found.created_by == Some(user.id);
    if !own {
        let role = organizations::role(&tx, org, user.id)?;
        if !role.is_some_and(OrgRole::manages) {
            return Err(err(
                403,
                "Only the creator, the covering user, or an admin can delete an override",
            ));
        }
    }
    oncall_overrides::delete(&tx, id)?;
    tx.commit()?;
    Ok(Json(json!({"message": "Override deleted"})))
}
