use super::Context;
use crate::{
    answers,
    api::{Api, Body, Method, segment},
    args::{Pagination, one_of},
    error::{Result, usage},
    time::{Range, Time, stamp},
};
use serde_json::{Value, json};

#[derive(clap::Subcommand)]
pub enum Command {
    Query(Query),
}

#[derive(clap::Args)]
pub struct Query {
    #[command(flatten)]
    range: Range,
    #[arg(long)]
    page: Option<u32>,
    #[arg(long)]
    page_size: Option<u32>,
    #[arg(long)]
    service: Option<String>,
    #[arg(long)]
    min_severity: Option<u8>,
    #[arg(long)]
    trace_id: Option<String>,
    #[arg(long)]
    search: Option<String>,
    #[arg(long)]
    search_type: Option<String>,
    #[arg(long)]
    order_by: Option<String>,
    #[arg(long)]
    sort_direction: Option<String>,
    #[arg(long, default_value = "")]
    logql: String,
    #[arg(long)]
    limit: Option<i64>,
    #[arg(long, default_value = "")]
    step: String,
}

/// Whether an answer holds the lines of a LogQL query.
pub fn is_loki(answer: &Value) -> bool {
    answer["data"]["resultType"] == "streams"
}

impl Command {
    pub fn run(&self, context: &Context) -> Result {
        let Self::Query(query) = self;
        let mut project = context.project()?;
        if !query.logql.trim().is_empty() {
            let path = format!("loki/{}/loki/api/v1/query_range", segment(&project.id));
            let form = Body::LokiForm(query.logql()?);
            return project.api.send(Method::POST, &path, &[], form);
        }
        let mut page = project.post("logs", query.body()?)?;
        answers::logs(&mut page);
        Ok(page)
    }
}

impl Query {
    pub fn newest_first(&self) -> bool {
        self.sort_direction.as_deref() != Some("asc")
    }

    fn sort_direction(&self) -> Result<&str> {
        let direction = self.sort_direction.as_deref().unwrap_or("desc");
        one_of("--sort-direction", direction, &["asc", "desc"])
    }

    fn logql(&self) -> Result {
        let filtered = [
            &self.service,
            &self.trace_id,
            &self.search,
            &self.search_type,
            &self.order_by,
        ];
        if filtered.into_iter().any(Option::is_some)
            || self.page.is_some()
            || self.page_size.is_some()
            || self.min_severity.is_some()
        {
            return Err(usage(
                "write filters in the LogQL expression and use --limit for the number of lines",
            ));
        }
        let limit = self.limit.unwrap_or(100);
        if !(1..=5000).contains(&limit) {
            return Err(usage("--limit must be between 1 and 5000"));
        }
        self.sort_direction()?;
        let (start, end) = self.range.resolve()?;
        let nanoseconds = |time: Time| {
            let count = time.timestamp_nanos_opt();
            count.ok_or_else(|| usage(format!("{time} is too far away")))
        };
        let mut form = json!({
            "query": self.logql.trim(),
            "direction": if self.newest_first() { "backward" } else { "forward" },
            "limit": limit,
            "start": nanoseconds(start)?,
            "end": nanoseconds(end)?,
        });
        if !self.step.trim().is_empty() {
            form["step"] = json!(self.step.trim());
        }
        Ok(form)
    }

    fn body(&self) -> Result {
        if self.limit.is_some() || !self.step.trim().is_empty() {
            return Err(usage("--limit and --step require --logql"));
        }
        let search_type = self.search_type.as_deref().unwrap_or("body");
        one_of("--search-type", search_type, &["body", "attribute"])?;
        let pagination = Pagination {
            page: self.page.unwrap_or(1),
            page_size: self.page_size.unwrap_or(50),
        };
        let (from, to) = self.range.resolve()?;
        Ok(json!({
            "fromDate": stamp(from),
            "toDate": stamp(to),
            "serviceName": self.service.as_deref().unwrap_or_default(),
            "minSeverity": self.min_severity.unwrap_or(0),
            "traceId": self.trace_id.as_deref().unwrap_or_default(),
            "search": self.search.as_deref().unwrap_or_default(),
            "searchType": search_type,
            "orderBy": self.order_by.as_deref().unwrap_or("timestamp"),
            "sortDirection": self.sort_direction()?,
            "pagination": pagination.body()?,
        }))
    }
}
