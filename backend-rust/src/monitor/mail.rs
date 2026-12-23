use super::*;
use lettre::{
    Message, SmtpTransport, Transport,
    message::{Mailbox, MultiPart, SinglePart},
    transport::smtp::{
        authentication::Credentials,
        client::{Tls, TlsParameters},
    },
};
use minijinja::{AutoEscape, Environment};

pub fn recipients(config: &Value) -> std::result::Result<Vec<Mailbox>, String> {
    let list = config["recipients"]
        .as_array()
        .map(Vec::as_slice)
        .unwrap_or_default();
    if list.is_empty() {
        return Err("at least one recipient is required".into());
    }
    if list.len() > 10 {
        return Err("maximum 10 recipients allowed".into());
    }
    list.iter()
        .map(|value| {
            let s = value.as_str().unwrap_or_default();
            s.parse::<Mailbox>()
                .ok()
                .filter(|_| !s.contains(['\n', '\r']))
                .ok_or_else(|| format!("invalid email address: {s}"))
        })
        .collect()
}

// The embedded templates use only simple lookups, conditions and a range over email fields.
fn template(name: &str) -> String {
    macro_rules! source {
        ($name:literal) => {
            include_str!(concat!(
                "../../../backend/app/services/emailtemplates/",
                $name,
                ".gohtml"
            ))
        };
    }
    let html = match name {
        "ai_flagged" => source!("ai_flagged"),
        "invitation" => source!("invitation"),
        "password_reset" => source!("password_reset"),
        "page" => source!("page"),
        "test" => source!("test"),
        "new_error" => source!("new_error"),
        "error_regression" => source!("error_regression"),
        "check_down" => source!("check_down"),
        "check_recovered" => source!("check_recovered"),
        _ => source!("alert"),
    };
    let mut ends = Vec::new();
    let mut output = String::new();
    let mut rest = html;
    while let Some((prefix, source)) = rest.split_once("{{") {
        output.push_str(prefix);
        let (tag, suffix) = source.split_once("}}").expect("unclosed email expression");
        rest = suffix;
        if let Some(field) = tag.strip_prefix("if .") {
            ends.push("{% endif %}");
            output.push_str(&format!("{{% if {field} %}}"));
        } else if let Some(field) = tag.strip_prefix("if not .") {
            ends.push("{% endif %}");
            output.push_str(&format!("{{% if not {field} %}}"));
        } else if let Some(field) = tag.strip_prefix("range .") {
            ends.push("{% endfor %}");
            output.push_str(&format!("{{% for item in {field} %}}"));
        } else if tag == "end" {
            output.push_str(ends.pop().expect("unmatched template end"));
        } else if tag == "." {
            output.push_str("{{ item }}");
        } else if matches!(tag, ".Label" | ".Value") {
            output.push_str(&format!("{{{{item{tag}}}}}"));
        } else {
            output.push_str(&format!("{{{{{} }}}}", tag.trim_start_matches('.')));
        }
    }
    output.push_str(rest);
    output
}

// Go renders the window row through EmailAlert.Window, a method the JSON payload does not carry.
fn with_window(data: &mut Value) {
    if let Some(minutes) = data["Alert"]["WindowMins"].as_i64() {
        data["Alert"]["Window"] = json!(rules::phrase(minutes));
    }
}

pub fn send(cfg: &Value, msg: &Value) -> anyhow::Result<()> {
    let setting = |key| env::var(key).unwrap_or_default();
    let severity = text(msg, "Severity").to_uppercase();
    let title = text(msg, "Subject");
    let (subject, color) = match severity.as_str() {
        "CRITICAL" => (format!("[CRITICAL] {title}"), "#cf222e"),
        "WARNING" => (format!("[WARNING] {title}"), "#9a6700"),
        "INFO" => (format!("[INFO] {title}"), "#0969da"),
        _ => (title.into(), ""),
    };
    let base = origin::public();
    let mut url = text(msg, "URL").to_owned();
    if url.starts_with('/') {
        url.insert_str(0, &base)
    }
    let mut plain = text(msg, "Body").trim_end_matches('\n').to_owned();
    if !url.is_empty() && !plain.contains(&url) {
        plain.push_str(&format!("\n\n{url}"))
    }
    let mut footer = String::new();
    let rule = text(msg, "RuleName");
    if msg["RuleType"] != "test" && !rule.is_empty() {
        footer = format!("You are receiving this because the notification rule {rule:?} fired.");
        plain.push_str(&format!("\n\n{footer}"));
    }
    if setting("SMTP_ENABLED") != "true" {
        let to: Vec<String> = recipients(cfg)
            .unwrap_or_default()
            .iter()
            .map(|m| m.email.to_string())
            .collect();
        crate::monitoring::log_local(&format!(
            "[EMAIL LOG] To: {}\nSubject: {subject}\nBody:\n{plain}",
            to.join(", ")
        ));
        return Ok(());
    }
    let mut engine = Environment::new();
    engine.set_auto_escape_callback(|_| AutoEscape::Html);
    let mut data = msg["Email"].clone();
    if data.is_null() {
        data = json!({"Template":"alert","Alert":{"Headline":msg["Body"]}})
    }
    with_window(&mut data);
    let html=engine.render_str(&template(text(&data,"Template")),json!({"Title":title,"Badge":severity,
        "BadgeColor":color,"LogoURL":format!("{base}/traceway-mark.png"),"URL":url,"Data":data,"Footer":footer}))?;
    let mut builder = Message::builder()
        .from(setting("SMTP_FROM").parse()?)
        .subject(subject);
    for address in recipients(cfg).map_err(anyhow::Error::msg)? {
        builder = builder.to(address)
    }
    let message = builder.multipart(
        MultiPart::alternative()
            .singlepart(SinglePart::plain(plain))
            .singlepart(SinglePart::html(html)),
    )?;
    let host = setting("SMTP_HOST");
    let username = setting("SMTP_USERNAME");
    let port = match setting("SMTP_PORT").as_str() {
        "" => 587,
        s => s.parse()?,
    };
    let tls = TlsParameters::new(host.clone())?;
    let mut client = SmtpTransport::builder_dangerous(&host)
        .port(port)
        .timeout(Some(Duration::from_secs(10)));
    if username.is_empty() {
        client = client.tls(Tls::Opportunistic(tls));
    } else {
        client = client
            .tls(Tls::Required(tls))
            .credentials(Credentials::new(username, setting("SMTP_PASSWORD")));
    }
    client.build().send(&message)?;
    Ok(())
}

pub fn send_raw(
    to: &[&str],
    subject: &str,
    html: &str,
    plain: &str,
    reply_to: Option<&str>,
) -> anyhow::Result<()> {
    let setting = |key| env::var(key).unwrap_or_default();
    if setting("SMTP_ENABLED") != "true" {
        crate::monitoring::log_local(&format!(
            "[EMAIL LOG] To: {}\nSubject: {subject}\nBody:\n{plain}",
            to.join(", ")
        ));
        return Ok(());
    }
    let mut builder = Message::builder()
        .from(setting("SMTP_FROM").parse()?)
        .subject(subject);
    for address in to {
        anyhow::ensure!(
            !address.contains(['\n', '\r']),
            "invalid email address: {address}"
        );
        builder = builder.to(address.parse::<Mailbox>()?);
    }
    if let Some(address) = reply_to {
        anyhow::ensure!(!address.contains(['\n', '\r']), "invalid reply address");
        builder = builder.reply_to(address.parse::<Mailbox>()?);
    }
    let message = builder.multipart(
        MultiPart::alternative()
            .singlepart(SinglePart::plain(plain.to_owned()))
            .singlepart(SinglePart::html(html.to_owned())),
    )?;
    let host = setting("SMTP_HOST");
    let username = setting("SMTP_USERNAME");
    let port = match setting("SMTP_PORT").as_str() {
        "" => 587,
        s => s.parse()?,
    };
    let tls = TlsParameters::new(host.clone())?;
    let mut client = SmtpTransport::builder_dangerous(&host)
        .port(port)
        .timeout(Some(Duration::from_secs(10)));
    if username.is_empty() {
        client = client.tls(Tls::Opportunistic(tls));
    } else {
        client = client
            .tls(Tls::Required(tls))
            .credentials(Credentials::new(username, setting("SMTP_PASSWORD")));
    }
    client.build().send(&message)?;
    Ok(())
}

pub fn preview(c: &Call) -> Result<Response> {
    if env::var("EMAIL_PREVIEW_ENABLED").as_deref() != Ok("true") {
        return Err(err(404, ""));
    }
    let cases = [
        (
            "ai_flagged",
            "WARNING",
            "[Acme Production] AI conversation flagged: password, ssn",
            "/ai-traces/conversations",
            "AI content review",
        ),
        (
            "alert",
            "WARNING",
            "[Acme Production] P95 latency 2480ms on GET /api/users/:id",
            "/endpoints",
            "Latency watch",
        ),
        (
            "check_down",
            "CRITICAL",
            "[Acme Production] Check \"Checkout API\" is down",
            "/monitors/7",
            "Monitor alerts",
        ),
        (
            "check_recovered",
            "INFO",
            "[Acme Production] Check \"Checkout API\" recovered",
            "/monitors/7",
            "Monitor alerts",
        ),
        (
            "error_regression",
            "CRITICAL",
            "[Acme Production] Resolved error reappeared: *fmt.wrapError",
            "/issues/9c7bc73da37328f2",
            "Critical errors",
        ),
        (
            "invitation",
            "",
            "Join Acme Inc on Traceway",
            "/accept-invitation?token=sample",
            "",
        ),
        (
            "new_error",
            "CRITICAL",
            "[Acme Production] New error: *fmt.wrapError",
            "/issues/9c7bc73da37328f2",
            "Critical errors",
        ),
        (
            "page",
            "CRITICAL",
            "[Page] [Acme Production] New error: *fmt.wrapError",
            "/ack/twk_sample",
            "",
        ),
        (
            "password_reset",
            "",
            "Reset your password",
            "/reset-password?token=sample",
            "",
        ),
        ("test", "INFO", "Traceway Test Notification", "", ""),
    ];
    let name = c.path.strip_prefix("email-preview/").unwrap_or_default();
    let mut list = String::from(
        "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><title>Traceway email previews</title></head><body><h1>Email previews</h1><ul>",
    );
    for (key, badge, title, path, rule) in cases {
        let subject = match key {
            "invitation" => "You've been invited to join Acme Inc on Traceway".to_owned(),
            "password_reset" => "Reset your Traceway password".to_owned(),
            _ => format!("[{badge}] {title}"),
        };
        if name.is_empty() {
            list += &format!(
                "<li><a href=\"/api/email-preview/{key}\">{key}</a> <code>{subject}</code></li>"
            );
            continue;
        }
        if key != name {
            continue;
        }
        if get(&c.query, "format") == "text" {
            return Ok(format!("Subject: {subject}\n\n").into_response());
        }
        let mut engine = Environment::new();
        engine.set_auto_escape_callback(|_| AutoEscape::Html);
        let color = match badge {
            "CRITICAL" => "#cf222e",
            "WARNING" => "#9a6700",
            _ => "#0969da",
        };
        let footer=match key{
            "password_reset"=>"This link expires in 1 hour. If you did not ask for a reset, you can safely ignore this email and your password stays unchanged.".to_owned(),
            "invitation"=>"This invitation expires in 7 days. If you did not expect it, you can safely ignore this email.".to_owned(),
            _ if rule.is_empty()=>String::new(),
            _=>format!("You are receiving this because the notification rule {rule:?} fired.")
        };
        let project = "Acme Production";
        let stack = "runtime error: invalid memory address or nil pointer dereference\n\tgithub.com/acme/api/handlers.(*UserHandler).Get\n\t\t/app/handlers/user.go:142";
        let data = json!({"InviterName":"Dana Whitfield","OrgName":"Acme Inc",
        "Test":{"Target":"notification channel"},
        "Check":{"ProjectName":project,"CheckName":"Checkout API","ConsecutiveFailures":3,"LastError":"dial tcp 10.0.0.4:443: i/o timeout"},
        "Alert":{"ProjectName":project,"ScopeLabel":"Endpoint","Scope":"GET /api/users/:id","Observed":"P95 2480ms","Threshold":"800ms","WindowMins":15,"Headline":"The P95 latency for GET /api/users/:id has reached 2480ms over the last 15 minutes (threshold: 800ms)."},
        "Flagged":{"ProjectName":project,"ConversationId":"conv_7f21ac","UserId":"8412","Terms":["password","ssn"]},
        "Page":{"BodyText":format!("A new error has been detected: *fmt.wrapError\n\nException ID: 01930f8c-2b1a-7f3e-9c4d-5a6b7c8d9e0f\nHash: 9c7bc73da37328f2\nEndpoint: GET /api/users/:id\n\nStack trace:\n{stack}"),"RuleName":"Critical errors","EventCount":4},
        "Exception":{"ProjectName":project,"ErrorType":"*fmt.wrapError","ExceptionId":"01930f8c-2b1a-7f3e-9c4d-5a6b7c8d9e0f","Hash":"9c7bc73da37328f2","OccurredAt":"2026-08-24 09:41:12 UTC","AppVersion":"1.9.19","ServerName":"api-blue-3","TraceLabel":"Endpoint","TraceName":"GET /api/users/:id","Attributes":[{"Label":"tenant","Value":"acme-prod"},{"Label":"user_id","Value":"8412"}],"StackTrace":format!("{stack}\n\tgithub.com/acme/api/store.(*Users).ByID\n\t\t/app/store/users.go:88")}});
        let mut data = data;
        with_window(&mut data);
        let url = if path.is_empty() {
            String::new()
        } else {
            format!("https://traceway.example.com{path}")
        };
        let base = origin::public();
        let html=engine.render_str(&template(name),json!({"Title":title,"Badge":badge,"BadgeColor":color,"LogoURL":format!("{base}/traceway-mark.png"),"URL":url,"Data":data,"Footer":footer})).map_err(internal)?;
        return Ok(axum::response::Html(html).into_response());
    }
    if !name.is_empty() {
        return Ok((
            StatusCode::NOT_FOUND,
            format!("no email template named {name:?}"),
        )
            .into_response());
    }
    list += "</ul></body></html>";
    Ok(axum::response::Html(list).into_response())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn embedded_templates_compile() {
        for name in [
            "test",
            "new_error",
            "error_regression",
            "check_down",
            "check_recovered",
            "alert",
        ] {
            Environment::new()
                .template_from_str(&template(name))
                .unwrap();
        }
    }
    #[test]
    fn alert_email_shows_the_window() {
        let mut data = json!({"Alert":{"Headline":"h","WindowMins":60}});
        with_window(&mut data);
        let mut engine = Environment::new();
        engine.set_auto_escape_callback(|_| AutoEscape::Html);
        let html = engine
            .render_str(&template("alert"), json!({"Data":data}))
            .unwrap();
        assert!(html.contains("last hour"), "{html}");
    }
}
