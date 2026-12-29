//! Endpoints and tasks by name, a page at a time.

use std::collections::HashSet;

use crate::{
    db::telemetry,
    error::Result,
    models::{
        page::Page,
        run::Kind,
        run_group::{Group, Order, Sort},
    },
    repositories::telemetry::{run_groups_query::grouped, scope::Scope},
};

/// The offsets of the endpoints of a project that are expected to be slow.
pub const SLOW: &str =
    "(SELECT endpoint,offset_ms FROM slow_endpoints FINAL WHERE project_id=?)";
/// What the requests of an endpoint are grouped by, and whether it streams.
pub const ENDPOINTS: (&str, &str) = ("e.endpoint,s.offset_ms,e.is_stream", "e.is_stream");

/// The score `Group::impact` computes, for ClickHouse to order and page by.
const IMPACT: &str = "greatest(if(stream=1,0,1-(satisfied+tolerating*0.5)/total),multiIf(rate>0.33,0.75,rate>0.2,0.5,rate>0.1,0.25,0),\
if(stream=1,0,multiIf(p99-slow*1e6>8e9,0.75,p99-slow*1e6>6e9,0.5,p99-slow*1e6>3e9,0.25,0)),\
if(name!='UNMATCHED' AND total>10,multiIf(client/total>0.5,0.75,client/total>0.25,0.5,0),0),\
multiIf((rate>0.1 AND bad>=500) OR (rate>0.05 AND bad>=2000) OR (rate>0.01 AND bad>=10000),0.75,\
(rate>0.1 AND bad>=50) OR (rate>0.05 AND bad>=500) OR (rate>0.01 AND bad>=2000),0.5,\
(rate>0.05 AND bad>=50) OR (rate>0.01 AND bad>=500),0.25,0))";

fn column(order: Order, kind: Kind) -> &'static str {
    match order {
        Order::Count => "total",
        Order::LastSeen => "seen",
        Order::P50 => "p50",
        Order::P95 => "p95",
        Order::P99 => "p99",
        Order::Average => "mean",
        Order::Impact if kind == Kind::Task => "total*(p95-p50)",
        Order::Impact => "impact",
    }
}

/// Every group of `scope`.
pub fn read(
    db: &telemetry::Connection,
    kind: Kind,
    scope: &Scope,
    _: fn(&[i64], f64) -> f64,
) -> Result<Vec<Group>> {
    grouped(db, kind, scope, "", "")
}

/// One page of the groups of `scope`, and how many there are.
pub fn page(
    db: &telemetry::Connection,
    kind: Kind,
    scope: &Scope,
    sort: Sort,
    page: Page,
) -> Result<(Vec<Group>, usize)> {
    let column = column(sort.order, kind);
    let impact = if column == "impact" {
        format!(
            ",if(stream=1,server,total-satisfied-tolerating) AS bad,bad/total AS rate,{IMPACT} AS impact"
        )
    } else {
        String::new()
    };
    let direction = if sort.ascending { "ASC" } else { "DESC" };
    let tail = format!(
        "ORDER BY {column} {direction},name LIMIT {} OFFSET {}",
        page.size(),
        page.offset()
    );
    let rows = grouped(db, kind, scope, &impact, &tail)?;
    let count = match all_names(&rows, page) {
        Some(count) => count,
        None => scope.count(db, &format!("uniq({})", kind.column()))?,
    };
    Ok((rows, count))
}

/// How many names there are, if `groups` are all of them: a first page that is not full. An endpoint
/// that sometimes streams has two groups.
fn all_names(groups: &[Group], page: Page) -> Option<usize> {
    let is_all = page.offset() == 0 && groups.len() < page.size();
    let names = groups.iter().map(|group| group.name.as_str());
    is_all.then(|| names.collect::<HashSet<_>>().len())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_first_page_that_is_not_full_has_every_name() {
        let groups: Vec<_> = ["GET /", "GET /events", "GET /events"]
            .into_iter()
            .map(|name| Group {
                name: name.into(),
                ..Default::default()
            })
            .collect();
        assert_eq!(all_names(&groups, Page::new(1, 4)), Some(2));
        assert_eq!(all_names(&[], Page::new(1, 4)), Some(0));
        assert_eq!(all_names(&groups, Page::new(1, 3)), None);
        assert_eq!(all_names(&groups, Page::new(2, 4)), None);
    }
}
