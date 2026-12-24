//! How metrics and labels are named. They are stored as they were sent, `host.name`, which most
//! clients of Prometheus can only write as `host_name`.

use std::collections::BTreeSet;

use promql_parser::{
    label::{MatchOp, Matcher},
    parser::{Call, Expr, LabelModifier},
};

use crate::query::{
    Labels,
    promql::{matchers, selector_of},
    tree::walk,
};

/// The classic form of a metric's name, with an underscore for each character it cannot have.
pub fn escape_metric(name: &str) -> String {
    escape(name, |c| c == ':')
}

fn escape_label(name: &str) -> String {
    escape(name, |_| false)
}

fn escape(name: &str, also: fn(char) -> bool) -> String {
    let kept = |(i, c): (usize, char)| {
        let is_kept = c == '_' || c.is_ascii_alphabetic() || i > 0 && c.is_ascii_digit() || also(c);
        if is_kept { c } else { '_' }
    };
    name.chars().enumerate().map(kept).collect()
}

/// Whether a matcher means a metric, by its name or by the classic form of it.
pub fn matches_metric(matcher: &Matcher, name: &str) -> bool {
    let escaped = escape_metric(name);
    if matches!(matcher.op, MatchOp::NotEqual | MatchOp::NotRe(_)) {
        matcher.is_match(name) && matcher.is_match(&escaped)
    } else {
        matcher.is_match(name) || matcher.is_match(&escaped)
    }
}

/// The names a query writes. A result has the names the query knows it by.
#[derive(Clone, Default)]
pub struct Names {
    metrics: BTreeSet<String>,
    labels: BTreeSet<String>,
}

impl Names {
    pub fn of(expr: &Expr) -> Self {
        let mut names = Self::default();
        walk(expr, &mut |expr| names.add_expr(expr));
        names
    }

    fn add_expr(&mut self, expr: &Expr) {
        if let Some(selector) = selector_of(expr) {
            self.add(&matchers(selector));
        }
        match expr {
            Expr::Aggregate(aggregate) => self.add_labels(&aggregate.modifier),
            Expr::Binary(binary) => {
                if let Some(modifier) = &binary.modifier {
                    self.add_labels(&modifier.matching);
                    let copied = modifier.card.labels();
                    let copied = copied.into_iter().flat_map(|copied| &copied.labels);
                    self.labels.extend(copied.cloned());
                }
            }
            Expr::Call(call) => self.labels.extend(label_arguments(call)),
            _ => {}
        }
    }

    fn add_labels(&mut self, modifier: &Option<LabelModifier>) {
        if let Some(modifier) = modifier {
            self.labels.extend(modifier.labels().labels.iter().cloned());
        }
    }

    pub fn add(&mut self, matchers: &[Matcher]) {
        for matcher in matchers {
            if matcher.name != "__name__" {
                self.labels.insert(matcher.name.clone());
            } else if matcher.op == MatchOp::Equal {
                self.metrics.insert(matcher.value.clone());
            }
        }
    }

    pub fn add_label(&mut self, name: &str) {
        self.labels.insert(name.to_owned());
    }

    fn metric(&self, name: &str) -> String {
        let escaped = escape_metric(name);
        if self.metrics.contains(&escaped) && !self.metrics.contains(name) {
            escaped
        } else {
            name.to_owned()
        }
    }

    /// The labels a tag becomes: both forms of its name when the query writes both.
    fn labels_of(&self, tag: &str) -> Vec<String> {
        let escaped = escape_label(tag);
        if escaped == tag || !self.labels.contains(&escaped) {
            vec![tag.to_owned()]
        } else if self.labels.contains(tag) {
            vec![tag.to_owned(), escaped]
        } else {
            vec![escaped]
        }
    }

    /// The labels of a series. Tags spelled exactly as a label go before those that only become
    /// one, and none replaces the name of the metric.
    pub fn labels(&self, metric: &str, tags: &Labels) -> Labels {
        let mut labels = Labels::from([("__name__".to_owned(), self.metric(metric))]);
        let tags = tags.iter().filter(|(_, value)| !value.is_empty());
        let named = tags.flat_map(|(tag, value)| {
            let labels = self.labels_of(tag).into_iter();
            labels.map(move |label| (label == *tag, label, value))
        });
        let (exact, escaped): (Vec<_>, Vec<_>) = named.partition(|(exact, ..)| *exact);
        for (_, label, value) in exact.into_iter().chain(escaped) {
            labels.entry(label).or_insert_with(|| value.clone());
        }
        labels
    }
}

/// The label names among the arguments of a function.
fn label_arguments(call: &Call) -> impl Iterator<Item = String> {
    let is_name: fn(usize) -> bool = match call.func.name {
        "label_replace" => |i| i == 1 || i == 3,
        "label_join" => |i| i == 1 || i >= 3,
        "sort_by_label" | "sort_by_label_desc" => |i| i >= 1,
        _ => |_| false,
    };
    let args = call.args.args.iter().enumerate();
    args.filter_map(move |(i, arg)| match &**arg {
        Expr::StringLiteral(name) if is_name(i) => Some(name.val.clone()),
        _ => None,
    })
}

#[cfg(test)]
mod tests {
    use super::{Names, escape_label, escape_metric};
    use crate::query::{Labels, promql::parse};

    fn labels<const N: usize>(pairs: [(&str, &str); N]) -> Labels {
        Labels::from(pairs.map(|(name, value)| (name.to_owned(), value.to_owned())))
    }

    #[test]
    fn a_result_has_the_names_the_query_writes() {
        let query = parse(r#"sum by (host_name) (http_requests{"host.name"="a"})"#).unwrap();
        assert_eq!(
            Names::of(&query).labels("http.requests", &labels([("host.name", "a"), ("x", "")])),
            labels([
                ("__name__", "http_requests"),
                ("host.name", "a"),
                ("host_name", "a")
            ])
        );
    }

    #[test]
    fn the_exact_name_of_a_label_goes_first() {
        let query = parse("sum by (host_name) (m)").unwrap();
        let tags = labels([("host_name", "b"), ("host.name", "a"), ("__name__", "c")]);
        assert_eq!(
            Names::of(&query).labels("m", &tags),
            labels([("__name__", "m"), ("host_name", "b")])
        );
    }

    #[test]
    fn classic_names() {
        assert_eq!(escape_metric("a.b:c9"), "a_b:c9");
        assert_eq!(escape_label("9a:b"), "_a_b");
    }
}
