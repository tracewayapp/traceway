//! Who is on call by a stored schedule.

use chrono::{DateTime, TimeDelta, Utc};

use super::rotation::{self, Definition, Resolved, StandIn};
use crate::{
    Connection,
    error::{Result, internal},
    json::object_or_default,
    models::oncall_schedule::{Override, Schedule},
    monitoring,
    repositories::transactional::{oncall_overrides, oncall_schedules},
    time::date,
};

impl Schedule {
    pub fn resolve(
        &self,
        db: &Connection,
        from: DateTime<Utc>,
        to: DateTime<Utc>,
    ) -> Result<Resolved> {
        let definition: Definition = object_or_default(&self.definition).map_err(internal)?;
        let stand_ins = oncall_overrides::list(db, self.id)?
            .iter()
            .map(Override::stand_in)
            .collect::<Result<Vec<_>>>()?;
        rotation::resolve(&definition, &self.timezone, &stand_ins, from, to)
    }
}

impl Override {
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
    let Some(schedule) = oncall_schedules::find(db, org, id)? else {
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
