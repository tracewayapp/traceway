//! Every email template with made-up content, for whoever works on one. Off by default.

use std::{env, fmt::Write, sync::Arc};

use axum::{
    Router,
    extract::{Path, State},
    http::StatusCode,
    response::{Html, IntoResponse, Response},
    routing::get,
};

use crate::services::mail::Mail;
use crate::{
    app::App,
    error::{Result, err, internal},
    middleware::{endpoint::public, extract::Query},
    notifications::message::{
        Alert, Attribute, Check, Email, Exception, Flagged, Message, Page, Severity,
    },
};

const PROJECT: &str = "Acme Production";
const STACK: &str = "runtime error: invalid memory address or nil pointer dereference\n\tgithub.com/acme/api/handlers.(*UserHandler).Get\n\t\t/app/handlers/user.go:142";

pub fn routes() -> Router<Arc<App>> {
    Router::new()
        .route("/api/email-preview", get(public(index)))
        .route("/api/email-preview/{template}", get(public(show)))
}

fn index(State(_): State<Arc<App>>) -> Result<Html<String>> {
    enabled()?;
    let mut page = String::from(
        "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><title>Traceway email previews</title></head><body><h1>Email previews</h1><ul>",
    );
    for message in samples() {
        let name = template(&message);
        let subject = Mail::from(&message).subject;
        let _ = write!(
            page,
            "<li><a href=\"/api/email-preview/{name}\">{name}</a> <code>{subject}</code></li>"
        );
    }
    page.push_str("</ul></body></html>");
    Ok(Html(page))
}

fn show(Path(name): Path<String>, query: Query) -> Result<Response> {
    enabled()?;
    let Some(message) = samples().into_iter().find(|m| template(m) == name) else {
        let unknown = format!("no email template named {name:?}");
        return Ok((StatusCode::NOT_FOUND, unknown).into_response());
    };
    let mail = Mail::from(&message);
    if query.text("format") == "text" {
        return Ok(format!("Subject: {}\n\n{}", mail.subject, mail.plain).into_response());
    }
    let html = mail.page.render(message.email.as_ref(), &message.body);
    Ok(Html(html.map_err(internal)?).into_response())
}

fn enabled() -> Result<()> {
    if env::var("EMAIL_PREVIEW_ENABLED").is_ok_and(|on| on == "true") {
        Ok(())
    } else {
        Err(err(404, "Not found"))
    }
}

fn template(message: &Message) -> &str {
    message.email.as_ref().map_or("", |email| &email.template)
}

fn sample(
    template: &str,
    severity: Severity,
    rule: &str,
    [subject, body, path]: [&str; 3],
    content: Email,
) -> Message {
    Message {
        subject: subject.into(),
        body: body.into(),
        severity,
        rule_name: rule.into(),
        url: format!("https://traceway.example.com{path}"),
        email: Some(Email {
            template: template.into(),
            ..content
        }),
        ..Message::default()
    }
}

/// In the order of their names.
fn samples() -> Vec<Message> {
    use Severity::{Critical, Info, Unset, Warning};
    let check = |failures: i64, error: &str| Email {
        check: Some(Check {
            project_name: PROJECT.into(),
            check_name: "Checkout API".into(),
            consecutive_failures: failures,
            last_error: error.into(),
        }),
        ..Email::default()
    };
    let exception = Email {
        exception: Some(Exception {
            project_name: PROJECT.into(),
            error_type: "*fmt.wrapError".into(),
            exception_id: "01930f8c-2b1a-7f3e-9c4d-5a6b7c8d9e0f".into(),
            hash: "9c7bc73da37328f2".into(),
            occurred_at: "2026-08-24 09:41:12 UTC".into(),
            app_version: "1.9.19".into(),
            server_name: "api-blue-3".into(),
            trace_label: "Endpoint".into(),
            trace_name: "GET /api/users/:id".into(),
            attributes: [("tenant", "acme-prod"), ("user_id", "8412")]
                .map(|(label, value)| Attribute {
                    label: label.into(),
                    value: value.into(),
                })
                .into(),
            stack_trace: format!(
                "{STACK}\n\tgithub.com/acme/api/store.(*Users).ByID\n\t\t/app/store/users.go:88"
            ),
        }),
        ..Email::default()
    };
    let error = format!(
        "A new error has been detected: *fmt.wrapError\n\nException ID: 01930f8c-2b1a-7f3e-9c4d-5a6b7c8d9e0f\nHash: 9c7bc73da37328f2\nEndpoint: GET /api/users/:id\n\nStack trace:\n{STACK}"
    );
    let latency = "The P95 latency for GET /api/users/:id has reached 2480ms over the last 15 minutes (threshold: 800ms).";
    vec![
        sample(
            "ai_flagged",
            Warning,
            "AI content review",
            [
                "[Acme Production] AI conversation flagged: password, ssn",
                "A conversation contains flagged terms: password, ssn.",
                "/ai-traces/conversations",
            ],
            Email {
                flagged: Some(Flagged {
                    project_name: PROJECT.into(),
                    conversation_id: "conv_7f21ac".into(),
                    user_id: "8412".into(),
                    terms: vec!["password".into(), "ssn".into()],
                }),
                ..Email::default()
            },
        ),
        sample(
            "alert",
            Warning,
            "Latency watch",
            [
                "[Acme Production] P95 latency 2480ms on GET /api/users/:id",
                latency,
                "/endpoints",
            ],
            Email {
                alert: Some(Alert {
                    project_name: PROJECT.into(),
                    headline: latency.into(),
                    scope_label: "Endpoint".into(),
                    scope: "GET /api/users/:id".into(),
                    observed: "P95 2480ms".into(),
                    threshold: "800ms".into(),
                    window_mins: 15,
                }),
                ..Email::default()
            },
        ),
        sample(
            "check_down",
            Critical,
            "Monitor alerts",
            [
                "[Acme Production] Check \"Checkout API\" is down",
                "The synthetic check \"Checkout API\" is failing (3 consecutive failures).",
                "/monitors/7",
            ],
            check(3, "dial tcp 10.0.0.4:443: i/o timeout"),
        ),
        sample(
            "check_recovered",
            Info,
            "Monitor alerts",
            [
                "[Acme Production] Check \"Checkout API\" recovered",
                "The synthetic check \"Checkout API\" is passing again.",
                "/monitors/7",
            ],
            check(0, ""),
        ),
        sample(
            "error_regression",
            Critical,
            "Critical errors",
            [
                "[Acme Production] Resolved error reappeared: *fmt.wrapError",
                &error,
                "/issues/9c7bc73da37328f2",
            ],
            exception.clone(),
        ),
        sample(
            "invitation",
            Unset,
            "",
            [
                "You've been invited to join Acme Inc on Traceway",
                "Dana Whitfield has invited you to join Acme Inc on Traceway. This invitation expires in 7 days.",
                "/accept-invitation?token=sample",
            ],
            Email {
                org_name: "Acme Inc".into(),
                inviter_name: "Dana Whitfield".into(),
                ..Email::default()
            },
        ),
        sample(
            "new_error",
            Critical,
            "Critical errors",
            [
                "[Acme Production] New error: *fmt.wrapError",
                &error,
                "/issues/9c7bc73da37328f2",
            ],
            exception,
        ),
        sample(
            "page",
            Critical,
            "",
            [
                "[Page] [Acme Production] New error: *fmt.wrapError",
                &error,
                "/ack/twk_sample",
            ],
            Email {
                page: Some(Page {
                    body_text: error.clone(),
                    rule_name: "Critical errors".into(),
                    event_count: 4,
                    escalation_level: 0,
                }),
                ..Email::default()
            },
        ),
        sample(
            "password_reset",
            Unset,
            "",
            [
                "Reset your Traceway password",
                "Use the link below to reset your Traceway password. This link expires in one hour.",
                "/reset-password?token=sample",
            ],
            Email::default(),
        ),
        Message::test(
            "notification channel",
            "This is a test notification from Traceway.",
        ),
    ]
}
