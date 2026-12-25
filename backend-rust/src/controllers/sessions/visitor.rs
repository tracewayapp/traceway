//! Visitor paths: the routes that sessions move through, step by step, as a Sankey diagram.

use std::{
    collections::{BTreeMap, BTreeSet},
    iter,
    sync::Arc,
    time::{Duration, Instant},
};

use axum::{
    Json,
    extract::{Query as Pairs, State},
};
use serde::{Deserialize, Serialize};
use serde_json::Value;

use super::{MAX, Time, attribute, window};
use crate::{
    app::App,
    controllers::account::Project,
    db::telemetry,
    error::{Error, Result, err, internal, validation},
    middleware::extract::Query,
    time::stamp,
};

const MAX_RECORDS: usize = 200_000;
const MAX_BYTES: usize = 16 << 20;
const TIMEOUT: Duration = Duration::from_secs(15);
const MAX_FILTERS: usize = 16;
/// Routes of a step that are shown. The rest are summed up.
const TOP_ROUTES: usize = 6;
const MAX_SUGGESTIONS: usize = 100;
const EVENT: &str = "event.name";

/// Keeps the sessions that have, or do not have, a record with this attribute.
#[derive(Default, Deserialize)]
#[serde(default)]
struct Filter {
    key: String,
    value: String,
    exclude: bool,
    contains: bool,
}

impl Filter {
    fn parse(text: &str) -> Option<Self> {
        let mut filter: Self = serde_json::from_str(text).ok()?;
        if filter.contains {
            filter.value = filter.value.to_lowercase();
        }
        (!filter.key.trim().is_empty()).then_some(filter)
    }

    fn matches(&self, record: &Record, attributes: &Value) -> bool {
        let value = if self.key == EVENT {
            Some(record.event.as_str()).filter(|event| !event.is_empty())
        } else {
            attributes[&self.key].as_str()
        };
        value.is_some_and(|value| {
            if self.contains {
                value.to_lowercase().contains(&self.value)
            } else {
                value == self.value
            }
        })
    }
}

/// What the filter editor wants to offer.
enum Suggest {
    Keys,
    Values { key: String, search: String },
}

struct Request {
    from: Time,
    to: Time,
    depth: usize,
    filters: Vec<Filter>,
    suggest: Option<Suggest>,
}

impl Request {
    fn parse(query: &Query, pairs: &[(String, String)]) -> Result<Self> {
        let (from, to) = window(query)?;
        if to - from > chrono::Duration::days(90) {
            return Err(validation("Choose a period of 90 days or less."));
        }
        let depth = match query.text("depth") {
            "" | "5" => 5,
            "10" => 10,
            "20" => 20,
            "all" => usize::MAX,
            _ => return Err(err(400, "Choose a depth of 5, 10, 20, or all.")),
        };
        let mut filters = Vec::new();
        let event = query.text("event").trim();
        if !event.is_empty() {
            filters.push(Filter {
                key: EVENT.into(),
                value: event.into(),
                ..Filter::default()
            });
        }
        for (_, text) in pairs.iter().filter(|(name, _)| name == "filter") {
            let filter = Filter::parse(text);
            filters.push(filter.ok_or_else(|| err(400, "Each filter needs an attribute key."))?);
        }
        if filters.len() > MAX_FILTERS {
            return Err(err(400, "Choose at most 16 session filters."));
        }
        let suggest = match (query.text("suggest"), query.text("key").trim()) {
            ("", _) => None,
            ("keys", _) => Some(Suggest::Keys),
            ("values", "") => return Err(err(400, "Choose an attribute key.")),
            ("values", key) => Some(Suggest::Values {
                key: key.into(),
                search: query.text("search").to_lowercase(),
            }),
            _ => return Err(err(400, "Choose key or value suggestions.")),
        };
        Ok(Self {
            from,
            to,
            depth,
            filters,
            suggest,
        })
    }

    /// Whether attributes other than the ones every record is read with are looked at.
    fn needs_attributes(&self) -> bool {
        self.suggest.is_some() || self.filters.iter().any(|filter| filter.key != EVENT)
    }
}

struct Record {
    session: String,
    event: String,
    route: String,
    /// It precedes the period, which only tells that its session began before it.
    early: bool,
    attributes: String,
}

/// What one session did in the period.
#[derive(Default)]
struct Journey {
    routes: Vec<String>,
    began_early: bool,
    ended: bool,
    /// A bit for each filter that a record matched.
    matched: u16,
    suggestions: BTreeSet<String>,
}

impl Journey {
    fn add(&mut self, record: Record, request: &Request) -> Result<()> {
        if !record.early && (request.suggest.is_some() || !request.filters.is_empty()) {
            let attributes: Value = serde_json::from_str(&record.attributes).map_err(internal)?;
            for (bit, filter) in request.filters.iter().enumerate() {
                if filter.matches(&record, &attributes) {
                    self.matched |= 1 << bit;
                }
            }
            if let Some(suggest) = &request.suggest {
                self.collect(suggest, &attributes);
            }
        }
        match record.event.as_str() {
            "session.start" => self.began_early |= record.early,
            "session.end" => self.ended = !record.early,
            "page_view" if !record.route.trim().is_empty() => {
                self.began_early |= record.early;
                if !self.began_early && self.routes.len() < request.depth {
                    self.routes.push(record.route.trim().to_owned());
                }
                self.ended = false;
            }
            _ => {}
        }
        Ok(())
    }

    fn collect(&mut self, suggest: &Suggest, attributes: &Value) {
        match suggest {
            Suggest::Keys => {
                let attributes = attributes.as_object().into_iter().flatten();
                let keys = attributes.filter(|(_, value)| *value != "");
                self.suggestions.extend(keys.map(|(key, _)| key.clone()));
            }
            Suggest::Values { key, search } => {
                let value = attributes[key].as_str().unwrap_or_default();
                if !value.is_empty() && value.to_lowercase().contains(search) {
                    self.suggestions.insert(value.to_owned());
                }
            }
        }
    }

    /// The routes it went through and, as `None`, that it ended there.
    fn stops(&self, depth: usize) -> impl Iterator<Item = Option<&str>> {
        let routes = self.routes.iter().map(|route| Some(route.as_str()));
        routes
            .chain(iter::repeat_n(None, usize::from(self.ended)))
            .take(depth)
    }
}

#[derive(Debug, Default, PartialEq, Serialize)]
pub(super) struct Graph {
    sessions: usize,
    nodes: Vec<Node>,
    links: Vec<Link>,
    suggestions: Vec<String>,
}

#[derive(Debug, PartialEq, Serialize)]
struct Node {
    /// From 1.
    step: usize,
    #[serde(flatten)]
    kind: Kind,
    sessions: usize,
}

#[derive(Debug, PartialEq, Serialize)]
#[serde(tag = "kind", rename_all = "lowercase")]
enum Kind {
    Route {
        route: String,
    },
    /// All routes of the step that are not among the most visited.
    Other,
    Exit,
}

/// How many sessions went from one node to another, which it names by their place in the list.
#[derive(Debug, PartialEq, Serialize)]
struct Link {
    source: usize,
    target: usize,
    sessions: usize,
}

pub(super) fn read(
    State(app): State<Arc<App>>,
    project: Project,
    query: Query,
    Pairs(pairs): Pairs<Vec<(String, String)>>,
) -> Result<Json<Graph>> {
    let request = Request::parse(&query, &pairs)?;
    let journeys = journeys(&app, &project.id, &request)?;
    let wanted = request
        .filters
        .iter()
        .enumerate()
        .fold(0, |bits, (bit, filter)| {
            bits | u16::from(!filter.exclude) << bit
        });
    let cohort: Vec<Journey> = journeys
        .into_values()
        .filter(|journey| {
            !journey.began_early && !journey.routes.is_empty() && journey.matched == wanted
        })
        .collect();
    Ok(Json(match &request.suggest {
        Some(suggest) => Graph {
            suggestions: suggestions(cohort, suggest, &request.filters),
            ..Graph::default()
        },
        None => graph(&cohort, request.depth),
    }))
}

/// Everything the period holds about each session, by its id.
fn journeys(app: &App, project: &str, request: &Request) -> Result<BTreeMap<String, Journey>> {
    let deadline = Instant::now() + TIMEOUT;
    let too_much =
        || validation("The selected period has too much data to load. Choose a shorter period.");
    let late = |error: Error| error.or_overdue(deadline, too_much());
    let needs_attributes = request.needs_attributes();
    let sql = format!(
        "SELECT sid,ev,route,timestamp<?1,{attributes} FROM
        (SELECT id,timestamp,{session} AS sid,coalesce({event},'') AS ev,coalesce({route},'') AS route,log_attributes
        FROM log_records WHERE project_id=?2 AND timestamp>=?3 AND timestamp<?4) events
        WHERE sid<>'' AND ((ev='page_view' AND trim(route)<>'') OR ev IN ('session.start','session.end'){all_events})
        ORDER BY timestamp,ev='session.end',id LIMIT {limit}",
        attributes = if needs_attributes { "log_attributes" } else { "'{}'" },
        session = attribute("log_attributes", "session.id"),
        event = attribute("log_attributes", EVENT),
        route = attribute("log_attributes", "http.route"),
        all_events = if request.filters.is_empty() && request.suggest.is_none() {
            ""
        } else {
            " OR timestamp>=?1"
        },
        limit = MAX_RECORDS + 1,
    );
    let db = app.view(Some(deadline)).map_err(late)?;
    let mut statement = db.prepare(&sql).map_err(|error| late(error.into()))?;
    let mut rows = statement
        .query(telemetry::params![
            stamp(request.from),
            project,
            stamp(request.from - MAX),
            stamp(request.to)
        ])
        .map_err(|error| late(error.into()))?;
    let mut journeys = BTreeMap::<String, Journey>::new();
    let (mut records, mut bytes) = (0, 0);
    while let Some(row) = rows.next().map_err(|error| late(error.into()))? {
        let mut record = Record {
            session: row.get(0)?,
            event: row.get(1)?,
            route: row.get(2)?,
            early: row.get(3)?,
            attributes: row.get(4)?,
        };
        records += 1;
        bytes += record.session.len() + record.event.len() + record.route.len();
        if needs_attributes {
            bytes += record.attributes.len();
        }
        if records > MAX_RECORDS || bytes > MAX_BYTES || Instant::now() > deadline {
            return Err(too_much());
        }
        let session = std::mem::take(&mut record.session);
        journeys.entry(session).or_default().add(record, request)?;
    }
    Ok(journeys)
}

/// What the sessions have to filter by, without what is filtered by already.
fn suggestions(cohort: Vec<Journey>, suggest: &Suggest, filters: &[Filter]) -> Vec<String> {
    let mut found: BTreeSet<String> = cohort
        .into_iter()
        .flat_map(|journey| journey.suggestions)
        .collect();
    for filter in filters {
        match suggest {
            Suggest::Keys if filter.key != EVENT => {
                found.remove(&filter.key);
            }
            Suggest::Values { key, .. }
                if filter.key == *key && !filter.contains && !filter.exclude =>
            {
                found.remove(&filter.value);
            }
            _ => {}
        }
    }
    let mut found = Vec::from_iter(found);
    if matches!(suggest, Suggest::Keys) {
        found.sort_by_key(|key| match key.as_str() {
            EVENT => 0,
            "user.id" => 1,
            _ => 2,
        });
    }
    found.truncate(MAX_SUGGESTIONS);
    found
}

fn graph(cohort: &[Journey], depth: usize) -> Graph {
    let mut steps = Vec::<BTreeMap<Option<&str>, usize>>::new();
    for journey in cohort {
        for (step, stop) in journey.stops(depth).enumerate() {
            if step == steps.len() {
                steps.push(BTreeMap::new());
            }
            *steps[step].entry(stop).or_default() += 1;
        }
    }

    let mut nodes = Vec::new();
    let mut places = Vec::with_capacity(steps.len());
    for (step, mut stops) in (1..).zip(steps) {
        let mut add = |kind, sessions| {
            nodes.push(Node {
                step,
                kind,
                sessions,
            });
            nodes.len() - 1
        };
        let mut place = BTreeMap::new();
        let exits = stops.remove(&None);
        let mut routes: Vec<_> = stops.into_iter().collect();
        routes.sort_by_key(|(_, sessions)| std::cmp::Reverse(*sessions));
        let others = routes.split_off(routes.len().min(TOP_ROUTES));
        for (stop, sessions) in routes {
            let route = stop.unwrap_or_default().to_owned();
            place.insert(stop, add(Kind::Route { route }, sessions));
        }
        if !others.is_empty() {
            let other = add(
                Kind::Other,
                others.iter().map(|(_, sessions)| sessions).sum(),
            );
            place.extend(others.into_iter().map(|(stop, _)| (stop, other)));
        }
        if let Some(sessions) = exits {
            place.insert(None, add(Kind::Exit, sessions));
        }
        places.push(place);
    }

    let mut links = BTreeMap::<(usize, usize), usize>::new();
    for journey in cohort {
        let mut stops = places
            .iter()
            .zip(journey.stops(depth))
            .map(|(place, stop)| place[&stop]);
        let Some(mut source) = stops.next() else {
            continue;
        };
        for target in stops {
            *links.entry((source, target)).or_default() += 1;
            source = target;
        }
    }
    let links = links.into_iter().map(|((source, target), sessions)| Link {
        source,
        target,
        sessions,
    });
    Graph {
        sessions: cohort.len(),
        nodes,
        links: links.collect(),
        suggestions: Vec::new(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn journey(routes: &[&str], ended: bool) -> Journey {
        Journey {
            routes: routes.iter().map(|route| (*route).to_owned()).collect(),
            ended,
            ..Journey::default()
        }
    }

    fn route(step: usize, route: &str, sessions: usize) -> Node {
        let route = route.to_owned();
        Node {
            step,
            kind: Kind::Route { route },
            sessions,
        }
    }

    #[test]
    fn a_step_shows_its_most_visited_routes_and_who_left() {
        let cohort = [journey(&["/", "/pay"], true), journey(&["/"], true)];
        let links = |links: Vec<Link>| {
            links
                .into_iter()
                .map(|link| (link.source, link.target, link.sessions))
                .collect::<Vec<_>>()
        };
        let exit = |step| Node {
            step,
            kind: Kind::Exit,
            sessions: 1,
        };
        let all = graph(&cohort, usize::MAX);
        assert_eq!(
            all.nodes,
            [route(1, "/", 2), route(2, "/pay", 1), exit(2), exit(3)]
        );
        assert_eq!(links(all.links), [(0, 1, 1), (0, 2, 1), (1, 3, 1)]);
        assert_eq!(graph(&cohort, 1).nodes, [route(1, "/", 2)]);
    }

    #[test]
    fn rare_routes_are_one_node() {
        let routes: Vec<_> = (0..9).map(|n| format!("/{n}")).collect();
        let cohort: Vec<_> = routes.iter().map(|r| journey(&[r], false)).collect();
        let nodes = graph(&cohort, 5).nodes;
        assert_eq!(nodes.len(), 7);
        assert_eq!((&nodes[6].kind, nodes[6].sessions), (&Kind::Other, 3));
    }
}
