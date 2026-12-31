use super::Context;
use crate::{
    args::one_of,
    error::{Result, usage},
    lists,
    time::{Range, stamp},
};
use serde_json::{Map, Value, json};

#[derive(clap::Subcommand)]
pub enum Command {
    /// Query a single metric over time
    Query(Query),
    /// Discover recorded metric names, types, units and tag keys, or values for one tag
    Discover {
        #[command(flatten)]
        range: Range,
        /// Metric name for tag-value discovery (requires --key)
        #[arg(long)]
        name: Option<String>,
        /// Tag key for value discovery (requires --name)
        #[arg(long)]
        key: Option<String>,
    },
}

#[derive(clap::Args)]
pub struct Query {
    #[command(flatten)]
    range: Range,
    /// Metric name (this or --promql is required)
    #[arg(long, default_value = "", hide_default_value = true)]
    name: String,
    /// A PromQL query to evaluate instead of a metric and aggregation, as a dashboard's PromQL source does
    #[arg(long, default_value = "", hide_default_value = true)]
    promql: String,
    /// Aggregation: avg, sum, count, min, max, rate, last, p50, p75, p90, p95, p99, good_ratio. Use percentiles and good_ratio with distribution metrics. Use last with point metrics. (default: avg)
    #[arg(long)]
    aggregation: Option<String>,
    /// good_ratio only: the share of observations at or under this value (rated web vitals have a default)
    #[arg(long)]
    threshold: Option<f64>,
    /// One value per series for the whole range, as an alert over that window computes it, instead of a time series
    #[arg(long)]
    whole_range: bool,
    /// Tag filter as key=value (repeatable)
    #[arg(long, value_parser = lists::list)]
    tag: Vec<String>,
    /// Tag to group series by
    #[arg(long)]
    group_by: Option<String>,
    /// Time bucket size in minutes (0 = auto)
    #[arg(long, default_value_t = 0)]
    interval_minutes: i64,
}

pub const AGGREGATIONS: [&str; 13] = [
    "avg",
    "sum",
    "count",
    "min",
    "max",
    "rate",
    "last",
    "p50",
    "p75",
    "p90",
    "p95",
    "p99",
    "good_ratio",
];

impl Command {
    pub fn run(&self, context: &Context) -> Result {
        let mut project = context.project()?;
        match self {
            Self::Query(query) => project.post("metrics/query", query.body()?),
            Self::Discover { range, name, key } => {
                let (path, tag) = match (name, key) {
                    (Some(name), Some(key)) => (
                        "metrics/discover/tags",
                        vec![("name", name.as_str()), ("key", key.as_str())],
                    ),
                    (None, None) => ("metrics/discover", vec![]),
                    _ => return Err(usage("pass both --name and --key to discover tag values")),
                };
                let (from, to) = range.resolve()?;
                let (from, to) = (stamp(from), stamp(to));
                let query = [&[("from", from.as_str()), ("to", &to)], &tag[..]].concat();
                project.get(path, &query)
            }
        }
    }
}

impl Query {
    fn body(&self) -> Result {
        let (from, to) = self.range.resolve()?;
        let mut query = self.query()?;
        query["tagFilters"] = self.tags()?.into();
        Ok(json!({
            "from": stamp(from),
            "to": stamp(to),
            "intervalMinutes": self.interval_minutes,
            "wholeRange": self.whole_range,
            "queries": [query],
        }))
    }

    fn query(&self) -> Result {
        let promql = self.promql.trim();
        if self.name.is_empty() == promql.is_empty() {
            return Err(usage("pass --name or --promql"));
        }
        if !promql.is_empty() {
            if self.aggregation.is_some() || self.group_by.is_some() || self.threshold.is_some() {
                return Err(usage("write aggregation and grouping in --promql"));
            }
            return Ok(json!({"type": "promql", "query": promql}));
        }
        let aggregation = self.aggregation.as_deref().unwrap_or("avg");
        one_of("--aggregation", aggregation, &AGGREGATIONS)?;
        if self.threshold.is_some() && aggregation != "good_ratio" {
            return Err(usage(
                "--threshold only applies to --aggregation good_ratio",
            ));
        }
        Ok(json!({
            "name": self.name,
            "aggregation": aggregation,
            "groupBy": self.group_by.as_deref().unwrap_or_default(),
            "threshold": self.threshold,
        }))
    }

    fn tags(&self) -> Result<Map<String, Value>> {
        let tags = lists::values(&self.tag).into_iter();
        tags.map(|tag| match tag.split_once('=') {
            Some((key, value)) if !key.is_empty() => Ok((key.to_owned(), value.into())),
            _ => Err(usage(format!("invalid --tag {tag:?}: expected key=value"))
                .hint("use --tag key=value (repeatable)")),
        })
        .collect()
    }
}
