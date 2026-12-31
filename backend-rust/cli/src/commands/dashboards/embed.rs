//! A link that shows a dashboard without an account.
use crate::{
    error::{Result, usage},
    time::{Time, stamp},
};
use chrono::SecondsFormat;
use serde_json::{Map, Value, json};

const MAX_DAYS: i64 = 90;
const MAX_TAGS: usize = 20;

pub struct Embed {
    pub timeframe: String,
    pub theme: String,
    pub tags: Map<String, Value>,
    pub from: Option<Time>,
    pub to: Option<Time>,
    pub expires_at: Option<Time>,
    pub days: Option<i64>,
}

fn seconds(time: Time) -> String {
    time.to_rfc3339_opts(SecondsFormat::Secs, true)
}

/// Whether a timeframe is like `30m`, `last42h` or `7d`.
fn is_timeframe(text: &str) -> bool {
    let text = text.strip_prefix("last").unwrap_or(text);
    let number = text.strip_suffix(['m', 'h', 'd']).unwrap_or_default();
    !number.is_empty() && !number.starts_with('0') && number.bytes().all(|b| b.is_ascii_digit())
}

impl Embed {
    fn problem(&self) -> Option<&'static str> {
        let relative = !self.timeframe.is_empty();
        let empty = |value: &Value| value.as_str().is_some_and(str::is_empty);
        Some(match (self.from, self.to) {
            (None, None) if relative && !is_timeframe(&self.timeframe) => {
                "timeframe must be a positive whole number followed by m, h or d, such as 30m, 42h or 7d"
            }
            (Some(_), _) | (_, Some(_)) if relative => {
                "use a relative timeframe or an explicit from and to range, not both"
            }
            (Some(_), None) | (None, Some(_)) => "a fixed range needs both from and to",
            (Some(from), Some(to)) if to < from => "to must not be before from",
            _ if self.days.is_some() && self.expires_at.is_some() => {
                "use an expiry in days or an expiry timestamp, not both"
            }
            _ if self
                .days
                .is_some_and(|days| !(1..=MAX_DAYS).contains(&days)) =>
            {
                "the expiry must be between 1 and 90 days"
            }
            _ if !matches!(self.theme.as_str(), "" | "light" | "dark") => {
                "theme must be light or dark"
            }
            _ if self.tags.len() > MAX_TAGS => "at most 20 tag filters can be applied",
            _ if self
                .tags
                .iter()
                .any(|(k, v)| k.trim().is_empty() || empty(v)) =>
            {
                "a tag filter needs a non-empty tag and value"
            }
            _ if self.tags.contains_key("__name__") => "__name__ cannot be a tag filter",
            _ => return None,
        })
    }

    pub fn check(&self) -> Result<()> {
        self.problem().map_or(Ok(()), |problem| Err(usage(problem)))
    }

    pub fn body(&self) -> Result {
        self.check()?;
        let mut body = json!({});
        if let (Some(from), Some(to)) = (self.from, self.to) {
            body["from"] = stamp(from).into();
            body["to"] = stamp(to).into();
        }
        if !self.tags.is_empty() {
            body["tagFilters"] = self.tags.clone().into();
        }
        if let Some(days) = self.days {
            body["expiresInDays"] = days.into();
        }
        if let Some(time) = self.expires_at {
            body["expiresAt"] = seconds(time).into();
        }
        Ok(body)
    }

    pub fn query(&self) -> Vec<(&'static str, &str)> {
        let query = [("theme", &*self.theme), ("timeframe", &*self.timeframe)];
        query
            .into_iter()
            .filter(|(_, value)| !value.is_empty())
            .collect()
    }

    pub fn validity(&self) -> String {
        match (self.days, self.expires_at) {
            (Some(1), _) => "for 1 day".into(),
            (Some(days), _) => format!("for {days} days"),
            (_, Some(time)) => format!("until {}", seconds(time)),
            _ => "for five minutes".into(),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::is_timeframe;

    #[test]
    fn timeframes() {
        for text in ["30m", "last42h", "7d"] {
            assert!(is_timeframe(text), "{text}");
        }
        for text in ["", "last", "m", "07d", "7w", "-7d", "1.5h", "7"] {
            assert!(!is_timeframe(text), "{text}");
        }
    }
}
