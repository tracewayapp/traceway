//! What SQL can do of a log query. It only ever narrows: every line it selects goes through the
//! query again.

use promql_parser::label::{MatchOp, Matcher};

use super::{
    ast::{LabelFilter, LabelItem, LabelSource, LineTest, LogQuery, Stage},
    limits::MAX_UNSCOPED_SEARCH,
    line::{LEVELS, is_error},
};
use crate::error::{Result, err};

/// A label SQL can read.
#[derive(Clone, Debug, PartialEq)]
pub enum Field {
    Service,
    Level,
    /// The first non-empty attribute of the name among those of the resource, the log and the scope.
    Attribute(String),
}

impl Field {
    /// The field of a label. A name with an underscore can stand for several attributes, so it has
    /// none.
    pub fn of(label: &str) -> Option<Self> {
        match label {
            "service_name" => Some(Self::Service),
            "detected_level" => Some(Self::Level),
            _ if label.starts_with(|c: char| c.is_ascii_alphabetic())
                && label.bytes().all(|b| b.is_ascii_alphanumeric()) =>
            {
                Some(Self::Attribute(label.to_owned()))
            }
            _ => None,
        }
    }
}

/// The field has one of the values, or with `negate` none of them.
#[derive(Clone, Debug)]
pub struct Condition {
    pub field: Field,
    pub values: Vec<String>,
    pub negate: bool,
}

impl Condition {
    /// What nothing fulfills.
    fn never() -> Self {
        Self {
            field: Field::Level,
            values: vec![],
            negate: false,
        }
    }

    fn of(matcher: &Matcher) -> Option<Self> {
        let field = Field::of(&matcher.name)?;
        if field == Field::Level {
            let levels = LEVELS.iter().filter(|level| matcher.is_match(level));
            return Some(Self {
                field,
                values: levels.map(|level| (*level).to_owned()).collect(),
                negate: false,
            });
        }
        let values = match &matcher.op {
            MatchOp::Equal | MatchOp::NotEqual => vec![matcher.value.clone()],
            MatchOp::Re(_) | MatchOp::NotRe(_) => alternatives(&matcher.value)?,
        };
        Some(Self {
            field,
            values,
            negate: matches!(matcher.op, MatchOp::NotEqual | MatchOp::NotRe(_)),
        })
    }

    fn narrows(&self) -> bool {
        !self.negate
            && !self.values.iter().any(String::is_empty)
            && (self.field != Field::Level || self.values.len() < LEVELS.len())
    }
}

/// The strings a regular expression matches when it is only a list of them, such as `api|web`, which
/// is what Grafana makes of a variable with several values.
fn alternatives(pattern: &str) -> Option<Vec<String>> {
    let mut found = vec![String::new()];
    let mut chars = pattern.chars();
    while let Some(c) = chars.next() {
        let literal = match c {
            '|' => {
                found.push(String::new());
                continue;
            }
            '\\' => chars.next().filter(|c| !c.is_ascii_alphanumeric())?,
            '.' | '+' | '*' | '?' | '(' | ')' | '[' | ']' | '{' | '}' | '^' | '$' => return None,
            c => c,
        };
        found.last_mut()?.push(literal);
    }
    found.sort();
    found.dedup();
    Some(found)
}

#[derive(Clone, Default)]
pub struct Filter {
    pub conditions: Vec<Condition>,
    /// Sets of conditions, one of which must hold as a whole.
    pub any: Vec<Vec<Condition>>,
    pub contains: Vec<String>,
    pub excludes: Vec<String>,
}

pub struct Plan {
    pub filter: Filter,
    /// Whether the filter keeps exactly the lines of the query and the query leaves their text and
    /// labels as they are, so that SQL can also limit and count them.
    pub exact: bool,
    searches_text: bool,
}

/// What the stages before one may have changed.
#[derive(Default)]
struct Changed {
    line: bool,
    labels: bool,
    /// Whether a line may have an error label.
    failed: bool,
}

impl Plan {
    pub fn new(query: &LogQuery) -> Self {
        let mut plan = Self {
            filter: Filter::default(),
            exact: true,
            searches_text: searches_text(&query.stages),
        };
        for matcher in &query.selector {
            match Condition::of(matcher) {
                Some(condition) => plan.filter.conditions.push(condition),
                None => plan.exact = false,
            }
        }
        let mut changed = Changed::default();
        for stage in &query.stages {
            if matches!(stage, Stage::Unwrap { .. }) {
                plan.exact = false;
                break;
            }
            plan.exact &= plan.filter.add(stage, &changed);
            changed.after(stage);
        }
        plan
    }

    /// Refuses to search the text of all lines of a long range. A selector such as
    /// `service_name=~".+"` still reads every one of them.
    pub fn check_text_search(&self, range: i64) -> Result<()> {
        if !self.searches_text
            || range <= MAX_UNSCOPED_SEARCH
            || self.filter.conditions.iter().any(Condition::narrows)
        {
            return Ok(());
        }
        Err(err(
            400,
            "body search over more than 24 hours requires a specific service, level or attribute filter; narrow the range or add a filter such as service_name=\"api\"",
        ))
    }
}

impl Filter {
    /// Takes over what it can of a stage, and says whether that is all the stage does.
    fn add(&mut self, stage: &Stage, changed: &Changed) -> bool {
        match stage {
            Stage::Line(filter) if !changed.line => {
                let text = |test: &LineTest| match test {
                    LineTest::Contains(text) => Some(text.clone()),
                    LineTest::Regex(_) | LineTest::Pattern(_) => None,
                };
                let Some(texts) = filter.any.iter().map(text).collect::<Option<Vec<_>>>() else {
                    return false;
                };
                match (filter.keep, texts.len()) {
                    (false, _) => self.excludes.extend(texts),
                    (true, 1) => self.contains.extend(texts),
                    _ => return false,
                }
                true
            }
            Stage::Labels(filter) if !changed.labels => {
                let mut matchers = vec![];
                let read = |m: &&Matcher| match is_error(&m.name) && !changed.failed {
                    true if m.is_match("") => Some(None),
                    true => Some(Some(Condition::never())),
                    false => Condition::of(m).map(Some),
                };
                let conditions = filter
                    .every_text(&mut matchers)
                    .then(|| matchers.iter().map(read).collect::<Option<Vec<_>>>())
                    .flatten();
                let all = conditions.is_some();
                self.conditions
                    .extend(conditions.into_iter().flatten().flatten());
                all
            }
            Stage::Drop(items) => only_errors(items),
            _ => false,
        }
    }
}

impl Changed {
    fn after(&mut self, stage: &Stage) {
        match stage {
            Stage::Line(_) | Stage::Unwrap { .. } => {}
            Stage::Labels(filter) => self.failed |= filter.compares_numbers(),
            Stage::Drop(items) => self.labels |= !only_errors(items),
            Stage::Decolorize | Stage::LineFormat(_) => (self.line, self.failed) = (true, true),
            Stage::Unpack => (self.line, self.labels, self.failed) = (true, true, true),
            Stage::Json(_)
            | Stage::Logfmt { .. }
            | Stage::Regexp(_)
            | Stage::Pattern(_)
            | Stage::LabelFormat(_)
            | Stage::Keep(_) => (self.labels, self.failed) = (true, true),
        }
    }
}

impl LabelFilter {
    /// Collects the matchers of a filter that is nothing but matchers which must all hold.
    fn every_text<'a>(&'a self, matchers: &mut Vec<&'a Matcher>) -> bool {
        match self {
            Self::Text(matcher) => {
                matchers.push(matcher);
                true
            }
            Self::All(filters) => filters.iter().all(|filter| filter.every_text(matchers)),
            Self::Number { .. } | Self::Any(_) => false,
        }
    }

    fn compares_numbers(&self) -> bool {
        match self {
            Self::Text(_) => false,
            Self::Number { .. } => true,
            Self::All(filters) | Self::Any(filters) => filters.iter().any(Self::compares_numbers),
        }
    }
}

fn only_errors(items: &[LabelItem]) -> bool {
    items.iter().all(|item| is_error(&item.name))
}

/// Whether the query searches the text of the lines: with a line filter, or with a label filter
/// after a stage that made labels of the text.
fn searches_text(stages: &[Stage]) -> bool {
    let mut has_text = false;
    stages.iter().any(|stage| {
        match stage {
            Stage::Line(_) => return true,
            Stage::Labels(_) => return has_text,
            Stage::Json(_)
            | Stage::Logfmt { .. }
            | Stage::Unpack
            | Stage::Regexp(_)
            | Stage::Pattern(_) => has_text = true,
            Stage::LineFormat(template) => has_text |= template.reads_line,
            Stage::LabelFormat(assignments) => {
                has_text |= assignments.iter().any(|(_, source)| {
                    matches!(source, LabelSource::Template(template) if template.reads_line)
                });
            }
            Stage::Decolorize | Stage::Drop(_) | Stage::Keep(_) | Stage::Unwrap { .. } => {}
        }
        false
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::query::loki::parse::{Parsed, parse};

    fn plan(query: &str) -> Plan {
        match parse(query) {
            Ok(Parsed::Log(query)) => Plan::new(&query),
            _ => panic!("{query}"),
        }
    }

    #[test]
    fn lists_of_strings() {
        let strings = |list: &[&str]| Some(list.iter().map(|s| (*s).to_owned()).collect());
        assert_eq!(alternatives("web|api|web"), strings(&["api", "web"]));
        assert_eq!(alternatives(r"a\.b"), strings(&["a.b"]));
        assert_eq!(alternatives("a.*"), None);
        assert_eq!(alternatives(r"\d"), None);
    }

    #[test]
    fn labels_sql_can_read() {
        assert_eq!(Field::of("service_name"), Some(Field::Service));
        assert_eq!(Field::of("region"), Some(Field::Attribute("region".into())));
        assert_eq!(Field::of("host_name"), None);
        assert_eq!(Field::of("9x"), None);
    }

    #[test]
    fn exact_when_sql_selects_the_lines_of_the_query() {
        for (query, exact) in [
            (
                r#"{service_name="a"} |= "x" != "y" or "z" | detected_level="error" and region="r""#,
                true,
            ),
            (
                r#"{service_name="a"} | __error__="" | drop __error__"#,
                true,
            ),
            (r#"{service_name="a"} | json"#, false),
            (r#"{host_name="a"}"#, false),
            (r#"{service_name=~"a.*"}"#, false),
            (r#"{service_name="a"} |= "x" or "y""#, false),
            (r#"{service_name="a"} | region="r" or region="s""#, false),
            (r#"{service_name="a"} | region > 1"#, false),
            (r#"{service_name="a"} | drop region | region="r""#, false),
            (r#"{service_name="a"} | decolorize |= "x""#, false),
        ] {
            assert_eq!(plan(query).exact, exact, "{query}");
        }
    }

    #[test]
    fn long_text_searches_need_a_label() {
        for (query, allowed) in [
            (r#"{service_name=~".+"} |= "x""#, false),
            (r#"{service_name=~".+"} | json | a="1""#, false),
            (
                r#"{service_name=~".+"} | label_format a=`{{__line__}}` | a="1""#,
                false,
            ),
            (r#"{service_name=~".+"} | json"#, true),
            (r#"{service_name="api"} |= "x""#, true),
            (
                r#"{service_name=~".+"} |= "x" | detected_level="error""#,
                true,
            ),
        ] {
            let plan = plan(query);
            let checked = plan.check_text_search(MAX_UNSCOPED_SEARCH + 1);
            assert_eq!(checked.is_ok(), allowed, "{query}");
            assert!(plan.check_text_search(MAX_UNSCOPED_SEARCH).is_ok());
        }
    }
}
