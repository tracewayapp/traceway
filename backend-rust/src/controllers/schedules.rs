//! On-call schedules: the calendar of a team, who is on call now, and who stands in for whom.

use std::{collections::BTreeMap, sync::Arc};

use axum::{
    Json, Router,
    extract::{Path, State},
    http::StatusCode,
    routing::{delete, get, post},
};
use chrono::{DateTime, TimeDelta, Utc};
use rusqlite::{OptionalExtension, params};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

use super::{
    escalation_policies,
    teams::{Summary, Team},
};
use crate::oncall::{
    Named, is_member,
    rotation::{self, Definition, Resolved, StandIn},
};
use crate::{
    Connection, Row,
    app::App,
    error::{Result, err, internal, validation},
    json::{canonical, object_or_default},
    middleware::{
        auth::Identity,
        endpoint::{Role, allow},
        extract::{Body, Query},
    },
    models::{organization::OrgRole, project::Project},
    monitoring,
    repositories::transactional::organizations,
    time::{date, display_date, now, stamp},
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

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Schedule {
    id: i64,
    organization_id: i64,
    team_id: i64,
    name: String,
    description: String,
    timezone: String,
    definition: Value,
    created_by: Option<i64>,
    created_at: String,
    updated_at: String,
}

impl Schedule {
    fn read(row: &Row) -> rusqlite::Result<Self> {
        Ok(Self {
            id: row.get("id")?,
            organization_id: row.get("organization_id")?,
            team_id: row.get("team_id")?,
            name: row.get("name")?,
            description: row.get("description")?,
            timezone: row.get("timezone")?,
            definition: row.get("definition")?,
            created_by: row.get("created_by")?,
            created_at: display_date(row.get("created_at")?),
            updated_at: display_date(row.get("updated_at")?),
        })
    }

    fn all(db: &Connection, org: i64, team: Option<i64>) -> Result<Vec<Self>> {
        Ok(db
            .prepare(
                "SELECT * FROM oncall_schedules WHERE organization_id=?1 AND (?2=0 OR team_id=?2)
                ORDER BY name,id",
            )?
            .query_map([org, team.unwrap_or_default()], Self::read)?
            .collect::<rusqlite::Result<_>>()?)
    }

    fn find(db: &Connection, org: i64, id: i64) -> Result<Self> {
        Self::known(db, org, id)?.ok_or_else(|| err(404, "Schedule not found"))
    }

    fn known(db: &Connection, org: i64, id: i64) -> Result<Option<Self>> {
        Ok(db
            .query_row(
                "SELECT * FROM oncall_schedules WHERE organization_id=? AND id=?",
                [org, id],
                Self::read,
            )
            .optional()?)
    }

    fn resolve(&self, db: &Connection, from: DateTime<Utc>, to: DateTime<Utc>) -> Result<Resolved> {
        let definition: Definition = object_or_default(&self.definition).map_err(internal)?;
        let stand_ins = Override::of(db, self.id)?
            .iter()
            .map(Override::stand_in)
            .collect::<Result<Vec<_>>>()?;
        rotation::resolve(&definition, &self.timezone, &stand_ins, from, to)
    }
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Override {
    id: i64,
    schedule_id: i64,
    user_id: i64,
    start_at: String,
    end_at: String,
    created_by: Option<i64>,
    created_at: String,
}

impl Override {
    fn of(db: &Connection, schedule: i64) -> Result<Vec<Self>> {
        Ok(db
            .prepare("SELECT * FROM oncall_overrides WHERE schedule_id=? ORDER BY created_at,id")?
            .query_map([schedule], Self::read)?
            .collect::<rusqlite::Result<_>>()?)
    }

    fn find(db: &Connection, schedule: i64, id: i64) -> Result<Self> {
        db.query_row(
            "SELECT * FROM oncall_overrides WHERE schedule_id=? AND id=?",
            [schedule, id],
            Self::read,
        )
        .optional()?
        .ok_or_else(|| err(404, "Override not found"))
    }

    fn read(row: &Row) -> rusqlite::Result<Self> {
        Ok(Self {
            id: row.get("id")?,
            schedule_id: row.get("schedule_id")?,
            user_id: row.get("user_id")?,
            start_at: display_date(row.get("start_at")?),
            end_at: display_date(row.get("end_at")?),
            created_by: row.get("created_by")?,
            created_at: display_date(row.get("created_at")?),
        })
    }

    fn stand_in(&self) -> Result<StandIn> {
        Ok(StandIn {
            user: self.user_id,
            start: date(&self.start_at)?,
            end: date(&self.end_at)?,
        })
    }
}

/// Who a page to this schedule goes to.
pub fn on_call(db: &Connection, org: i64, id: i64, at: DateTime<Utc>) -> Result<Option<i64>> {
    let Some(schedule) = Schedule::known(db, org, id)? else {
        return Ok(None);
    };
    match schedule.resolve(db, at, at + TimeDelta::nanoseconds(1)) {
        Ok(resolved) => Ok(resolved.shifts.first().map(|shift| shift.user_id)),
        // The other targets of the page must not wait for this one to be repaired.
        Err(error) => {
            monitoring::capture(format!(
                "schedule {id} definition no longer parses, resolving to nobody on call: {error:?}"
            ));
            Ok(None)
        }
    }
}

#[derive(Clone, Serialize)]
struct Person {
    name: String,
    email: String,
}

fn people(db: &Connection, org: i64) -> Result<BTreeMap<i64, Person>> {
    Ok(db
        .prepare(
            "SELECT u.id,u.name,u.email FROM organization_users m JOIN users u ON u.id=m.user_id
            WHERE m.organization_id=?",
        )?
        .query_map([org], |row| {
            let (name, email) = (row.get(1)?, row.get(2)?);
            Ok((row.get(0)?, Person { name, email }))
        })?
        .collect::<rusqlite::Result<_>>()?)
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
    let people = people(db, org)?;
    let describe = |user_id: i64| {
        let person = people.get(&user_id)?.clone();
        Some(OnCall { user_id, person })
    };
    let now = Utc::now();
    let mut schedules = vec![];
    for schedule in Schedule::all(db, org, Some(team))? {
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
    for team in Summary::all(&db, org)? {
        let schedules = schedules_now(&db, org, team.team.id)?;
        teams.push(json!({"team": team, "schedules": schedules}));
    }
    Ok(Json(json!({"teams": teams})))
}

fn on_call_for_project(State(app): State<Arc<App>>, project: Project) -> Result<Json<Value>> {
    let db = app.read()?;
    let team = Team::owning(&db, &project.id)?;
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
    let schedules = Schedule::all(&*app.read()?, org, None)?;
    Ok(Json(json!({"schedules": schedules})))
}

fn show(State(app): State<Arc<App>>, Path((org, id)): Path<(i64, i64)>) -> Result<Json<Value>> {
    let db = app.read()?;
    let schedule = Schedule::find(&db, org, id)?;
    let overrides = Override::of(&db, id)?;
    Ok(Json(json!({"schedule": schedule, "overrides": overrides})))
}

fn timeline(
    State(app): State<Arc<App>>,
    Path((org, id)): Path<(i64, i64)>,
    query: Query,
) -> Result<Json<Value>> {
    let db = app.read()?;
    let schedule = Schedule::find(&db, org, id)?;
    let (from, to) = (date(query.text("from"))?, date(query.text("to"))?);
    if to <= from || to - from > MAX_TIMELINE {
        return Err(err(400, "The timeline range can span at most 62 days"));
    }
    let Resolved { layers, shifts } = schedule.resolve(&db, from, to)?;
    let people = people(&db, org)?;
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
        let team = db
            .prepare("SELECT 1 FROM teams WHERE id=? AND organization_id=?")?
            .exists([self.team_id, org])?;
        if !team {
            return Err(validation(
                "The schedule must belong to a team in this organization.",
            ));
        }
        let mut timezone = self.timezone.clone();
        if timezone.is_empty() {
            let of_organization: Option<String> = db.query_row(
                "SELECT timezone FROM organizations WHERE id=?",
                [org],
                |row| row.get(0),
            )?;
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
    let (timezone, definition) = input.checked(&tx, org, None)?;
    let id = tx.query_row(
        "INSERT INTO oncall_schedules(organization_id,team_id,name,description,timezone,definition,
            created_by,created_at,updated_at)
        VALUES(?,?,?,?,?,?,?,?,?8) RETURNING id",
        params![
            org,
            input.team_id,
            input.name,
            input.description,
            timezone,
            definition,
            user.id,
            now()
        ],
        |row| row.get(0),
    )?;
    let schedule = Schedule::find(&tx, org, id)?;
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
    Schedule::find(&tx, org, id)?;
    let (timezone, definition) = input.checked(&tx, org, Some(id))?;
    tx.execute(
        "UPDATE oncall_schedules SET team_id=?,name=?,description=?,timezone=?,definition=?,updated_at=?
        WHERE id=?",
        params![
            input.team_id,
            input.name,
            input.description,
            timezone,
            definition,
            now(),
            id
        ],
    )?;
    let schedule = Schedule::find(&tx, org, id)?;
    tx.commit()?;
    Ok(Json(schedule))
}

fn remove(State(app): State<Arc<App>>, Path((org, id)): Path<(i64, i64)>) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    Schedule::find(&tx, org, id)?;
    escalation_policies::check_unused(&tx, org, "schedule", &[id], "This schedule is used by")?;
    tx.execute("DELETE FROM oncall_schedules WHERE id=?", [id])?;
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
    Schedule::find(&tx, org, schedule)?;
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
    let id = tx.query_row(
        "INSERT INTO oncall_overrides(schedule_id,user_id,start_at,end_at,created_by,created_at)
        VALUES(?,?,?,?,?,?) RETURNING id",
        params![
            schedule,
            input.user_id,
            stamp(start),
            stamp(end),
            user.id,
            now()
        ],
        |row| row.get(0),
    )?;
    let created = Override::find(&tx, schedule, id)?;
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
    Schedule::find(&tx, org, schedule)?;
    let found = Override::find(&tx, schedule, id)?;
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
    tx.execute("DELETE FROM oncall_overrides WHERE id=?", [id])?;
    tx.commit()?;
    Ok(Json(json!({"message": "Override deleted"})))
}
