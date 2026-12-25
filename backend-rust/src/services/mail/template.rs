//! The HTML of an email.
//!
//! The templates are the ones of the Go server, whose syntax is close to minijinja's. They only look
//! up fields, test them and loop over them, so they are translated when they are first needed.

use std::sync::LazyLock;

use minijinja::{AutoEscape, Environment};
use serde_json::json;

use crate::{
    middleware::origin,
    notifications::message::{Alert, Email, Severity, window},
};

macro_rules! sources {
    ($($name:literal),* $(,)?) => {
        &[$((
            $name,
            include_str!(concat!("../../../../backend/app/services/emailtemplates/", $name, ".gohtml")),
        )),*]
    };
}

const SOURCES: &[(&str, &str)] = sources![
    "ai_flagged",
    "alert",
    "check_down",
    "check_recovered",
    "error_regression",
    "invitation",
    "new_error",
    "page",
    "password_reset",
    "test",
];

/// Says what any message says, for one that names no template of ours.
const FALLBACK: &str = "alert";

static TEMPLATES: LazyLock<Environment<'static>> = LazyLock::new(|| {
    let mut templates = Environment::new();
    templates.set_auto_escape_callback(|_| AutoEscape::Html);
    for (name, source) in SOURCES {
        templates
            .add_template_owned(*name, translated(source))
            .expect("the embedded email templates are valid");
    }
    templates
});

/// What every template shows around its own content.
pub struct Page {
    pub title: String,
    pub severity: Severity,
    pub url: String,
    pub footer: String,
}

impl Page {
    pub fn render(&self, email: Option<&Email>, body: &str) -> anyhow::Result<String> {
        let plain = || Email {
            template: FALLBACK.into(),
            alert: Some(Alert {
                headline: body.into(),
                ..Alert::default()
            }),
            ..Email::default()
        };
        let email = email.cloned().unwrap_or_else(plain);
        let template = TEMPLATES
            .get_template(&email.template)
            .or_else(|_| TEMPLATES.get_template(FALLBACK))?;
        let mut data = json!(email);
        if let Some(alert) = email.alert.filter(|alert| alert.window_mins != 0) {
            data["Alert"]["Window"] = json!(window(alert.window_mins));
        }
        Ok(template.render(json!({
            "Title": self.title,
            "Badge": self.severity.as_str().to_uppercase(),
            "BadgeColor": color(self.severity),
            "LogoURL": format!("{}/traceway-mark.png", origin::public()),
            "URL": self.url,
            "Data": data,
            "Footer": self.footer,
        }))?)
    }
}

fn color(severity: Severity) -> &'static str {
    match severity {
        Severity::Critical => "#cf222e",
        Severity::Warning => "#9a6700",
        Severity::Info => "#0969da",
        Severity::Unset => "",
    }
}

/// Go's template syntax as minijinja's.
fn translated(source: &str) -> String {
    let mut ends = vec![];
    let mut output = String::with_capacity(source.len());
    let mut rest = source;
    while let Some((text, tag)) = rest.split_once("{{") {
        output.push_str(text);
        let (tag, after) = tag.split_once("}}").unwrap_or((tag, ""));
        rest = after;
        if let Some(field) = tag.strip_prefix("if .") {
            ends.push("{% endif %}");
            output += &format!("{{% if {field} %}}");
        } else if let Some(field) = tag.strip_prefix("if not .") {
            ends.push("{% endif %}");
            output += &format!("{{% if not {field} %}}");
        } else if let Some(field) = tag.strip_prefix("range .") {
            ends.push("{% endfor %}");
            output += &format!("{{% for item in {field} %}}");
        } else {
            match tag {
                "end" => output += ends.pop().unwrap_or_default(),
                "." => output += "{{ item }}",
                ".Label" | ".Value" => output += &format!("{{{{ item{tag} }}}}"),
                field => output += &format!("{{{{ {} }}}}", field.trim_start_matches('.')),
            }
        }
    }
    output + rest
}

#[cfg(test)]
mod tests {
    use super::*;

    fn rendered(email: Option<Email>) -> String {
        let page = Page {
            title: "Title".into(),
            severity: Severity::Info,
            url: String::new(),
            footer: String::new(),
        };
        page.render(email.as_ref(), "Hello <world>").unwrap()
    }

    #[test]
    fn every_template_is_valid() {
        assert_eq!(TEMPLATES.templates().count(), SOURCES.len());
    }

    #[test]
    fn a_message_without_a_template_shows_its_body() {
        assert!(rendered(None).contains("Hello &lt;world&gt;"));
    }

    #[test]
    fn an_alert_shows_its_window() {
        let html = rendered(Some(Email {
            template: "alert".into(),
            alert: Some(Alert {
                headline: "h".into(),
                window_mins: 60,
                ..Alert::default()
            }),
            ..Email::default()
        }));
        assert!(html.contains("last hour"), "{html}");
    }
}
