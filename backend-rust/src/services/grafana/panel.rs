//! Turns a panel into a widget and its queries into sources.

use serde_json::{Value, json};

use super::{MAX_QUERY, fallback, tempo, text, variables::Variables};
use crate::{
    controllers::dashboards::definition::Widget,
    error::Result,
    query::{validate_logql_widget, validate_widget},
};

pub struct Converter {
    variables: Variables,
    pub warnings: Vec<String>,
}

impl Converter {
    pub fn new(dashboard: &Value) -> Self {
        Self {
            variables: Variables::new(dashboard),
            warnings: vec![],
        }
    }

    pub fn panel(&mut self, panel: &Value) -> Result<Option<Widget>> {
        let title = text(panel, "title").trim();
        let label = match title {
            "" => "untitled panel".to_owned(),
            title => format!("panel {title:?}"),
        };
        let Some(widget_type) = widget_type(text(panel, "type")) else {
            self.warnings.push(format!(
                "Skipped {label}: unsupported panel type {:?}.",
                text(panel, "type")
            ));
            return Ok(None);
        };
        if text(panel, "type") == "piechart" {
            self.warnings.push(format!(
                "Converted {label} from a pie chart to a bar chart."
            ));
        }
        let mut sources = vec![];
        let targets = panel["targets"].as_array().into_iter().flatten();
        for target in targets.filter(|target| target["hide"] != true) {
            sources.extend(self.source(target, panel, &label)?);
        }
        if sources.is_empty() {
            self.warnings
                .push(format!("Skipped {label}: no convertible queries."));
            return Ok(None);
        }
        if matches!(widget_type, "single_value" | "gauge") {
            for source in &mut sources {
                if source["aggregation"] == "avg" {
                    source["aggregation"] = json!("last");
                }
            }
        }
        Ok(Some(Widget {
            title: if title.is_empty() { "Untitled" } else { title }.into(),
            widget_type: widget_type.into(),
            config: layout(panel, sources),
            ..Widget::default()
        }))
    }

    fn source(&mut self, target: &Value, panel: &Value, label: &str) -> Result<Option<Value>> {
        let data_source = self.variables.data_source(target, panel);
        let unnamed = matches!(data_source.as_str(), "" | "mixed");
        if data_source == "tempo" || unnamed && target["queryType"] == "traceql" {
            return Ok(self.tempo(target, label));
        }
        let query = text(target, "expr").trim();
        if query.is_empty() {
            return Ok(None);
        }
        if !matches!(data_source.as_str(), "" | "prometheus" | "loki") {
            self.warnings.push(format!(
                "Skipped a query of {label}: only Prometheus, Loki and Tempo queries can be converted."
            ));
            return Ok(None);
        }
        let language = match data_source.as_str() {
            "loki" => Language::LogQl,
            _ => Language::PromQl,
        };
        let problem = match self.query(language, query, label)? {
            Ok(query) => {
                let mut source = json!({"type": language.name(), "query": query});
                set_label(&mut source, text(target, "legendFormat"));
                return Ok(Some(source));
            }
            Err(problem) => problem,
        };
        if language == Language::LogQl {
            self.warnings
                .push(format!("Skipped a Loki query of {label}: {problem}."));
            return Ok(None);
        }
        self.warnings.push(format!(
            "Unwrapped a query of {label} into a metric source: {problem}."
        ));
        let legend = text(target, "legendFormat");
        Ok(fallback::source(query, legend, label, &mut self.warnings))
    }

    /// A query that a widget can hold, without its variables if it only fails because of them, or
    /// what is wrong with it.
    fn query(
        &mut self,
        language: Language,
        query: &str,
        label: &str,
    ) -> Result<std::result::Result<String, String>> {
        let Some(problem) = language.problem(query)? else {
            return Ok(Ok(query.to_owned()));
        };
        let rewritten = match query.len() {
            ..=MAX_QUERY => self.variables.rewrite(query),
            _ => None,
        };
        let Some(rewritten) = rewritten
            .filter(|r| !(r.dropped.is_empty() && r.pinned.is_empty()))
            .filter(|r| r.query.len() <= MAX_QUERY)
        else {
            return Ok(Err(problem));
        };
        if language.problem(&rewritten.query)?.is_some() {
            return Ok(Err(problem));
        }
        self.warn_pinned(&rewritten.pinned, label);
        if !rewritten.dropped.is_empty() {
            self.warnings.push(format!(
                "Dropped {} from a query of {label}: the query no longer filters on those variables and may show more data.",
                rewritten.dropped.join(", ")
            ));
        }
        Ok(Ok(rewritten.query))
    }

    fn tempo(&mut self, target: &Value, label: &str) -> Option<Value> {
        let (source, pinned) = match tempo::source(&self.variables, target) {
            Ok(found) => found,
            Err(problem) => {
                self.warnings
                    .push(format!("Skipped a Tempo query of {label}: {problem}."));
                return None;
            }
        };
        self.warn_pinned(&pinned, label);
        let step = text(target, "step");
        if source["instant"] != true && !step.trim().is_empty() {
            self.warnings.push(format!(
                "The TraceQL query in {label} uses the dashboard interval instead of Grafana's step {step:?}."
            ));
        }
        Some(source)
    }

    fn warn_pinned(&mut self, pinned: &[String], label: &str) {
        if !pinned.is_empty() {
            self.warnings.push(format!(
                "Fixed {} at the saved selection in {label}. Traceway has no dashboard variables.",
                pinned.join(", ")
            ));
        }
    }
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Language {
    PromQl,
    LogQl,
}

impl Language {
    fn name(self) -> &'static str {
        match self {
            Self::PromQl => "promql",
            Self::LogQl => "logql",
        }
    }

    /// Why a widget cannot hold the query, if it cannot.
    fn problem(self, query: &str) -> Result<Option<String>> {
        let (checked, prefix) = match self {
            Self::PromQl => (validate_widget(query), "PromQL: "),
            Self::LogQl => (validate_logql_widget(query), "LogQL: "),
        };
        match checked {
            Ok(()) => Ok(None),
            Err(failed) if failed.is_server_error() => Err(failed),
            Err(refused) => {
                let message = refused.message();
                let message = message.strip_prefix(prefix).unwrap_or(message);
                Ok(Some(message.to_owned()))
            }
        }
    }
}

fn widget_type(panel_type: &str) -> Option<&'static str> {
    Some(match panel_type {
        "timeseries" | "graph" | "state-timeline" => "line_chart",
        "stat" | "singlestat" => "single_value",
        "gauge" | "bargauge" => "gauge",
        "barchart" | "bar chart" | "piechart" => "bar_chart",
        "table" | "table-old" => "table",
        _ => return None,
    })
}

/// Names the source's series, unless the legend is a template or left to Grafana.
pub fn set_label(source: &mut Value, legend: &str) {
    let legend = legend.trim();
    if !matches!(legend, "" | "__auto") && !legend.contains("{{") {
        source["label"] = json!(legend);
    }
}

fn layout(panel: &Value, sources: Vec<Value>) -> Value {
    let grid = |side: &str| panel["gridPos"][side].as_i64().unwrap_or_default();
    let col_span = match grid("w") {
        16.. => 3,
        10.. => 2,
        _ => 1,
    };
    let size = match grid("h") {
        12.. => "lg",
        8.. => "md",
        _ => "sm",
    };
    let mut config = json!({"colSpan": col_span, "size": size, "sources": sources});
    let unit = unit(text(&panel["fieldConfig"]["defaults"], "unit"));
    if !unit.is_empty() {
        config["unit"] = json!(unit);
    }
    config
}

fn unit(grafana: &str) -> &str {
    match grafana {
        "percent" | "percentunit" => "%",
        "bytes" | "decbytes" => "By",
        "deckbytes" => "KiBy",
        "decmbytes" => "MiBy",
        "decgbytes" => "GiBy",
        "seconds" => "s",
        "reqps" => "req/s",
        "short" | "none" => "",
        other => other,
    }
}
