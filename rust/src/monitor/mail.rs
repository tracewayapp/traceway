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
        } else if matches!(tag, ".Label" | ".Value") {
            output.push_str(&format!("{{{{item{tag}}}}}"));
        } else {
            output.push_str(&format!("{{{{{} }}}}", tag.trim_start_matches('.')));
        }
    }
    output.push_str(rest);
    output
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
    let base = setting("APP_BASE_URL").trim_end_matches('/').to_owned();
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
        println!("{subject}\n{plain}");
        return Ok(());
    }
    let mut engine = Environment::new();
    engine.set_auto_escape_callback(|_| AutoEscape::Html);
    let mut data = msg["Email"].clone();
    if data.is_null() {
        data = json!({"Template":"alert","Alert":{"Headline":msg["Body"]}})
    }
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
}
