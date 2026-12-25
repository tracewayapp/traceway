//! Email: the templates it is written with, and the relay it leaves through.

mod template;

use std::{env, time::Duration};

use anyhow::{Context, ensure};
use lettre::{
    SmtpTransport, Transport,
    message::{Mailbox, MultiPart, SinglePart},
    transport::smtp::{
        authentication::Credentials,
        client::{Tls, TlsParameters},
    },
};
use serde::Deserialize;
use serde_json::{Value, json};

use crate::notifications::message::{Message, Severity};
use crate::{middleware::origin, monitoring, unwind};
use template::Page;

const MAX_RECIPIENTS: usize = 10;
const TIMEOUT: Duration = Duration::from_secs(10);

/// The settings of an email channel.
#[derive(Clone, Debug, Default, Deserialize)]
#[serde(default)]
pub struct Config {
    recipients: Vec<String>,
}

impl Config {
    pub fn to(email: &str) -> Self {
        Self {
            recipients: vec![email.into()],
        }
    }

    pub fn validate(&self) -> Result<(), String> {
        self.mailboxes().map(drop)
    }

    fn mailboxes(&self) -> Result<Vec<Mailbox>, String> {
        if self.recipients.is_empty() {
            return Err("at least one recipient is required".into());
        }
        if self.recipients.len() > MAX_RECIPIENTS {
            return Err(format!("maximum {MAX_RECIPIENTS} recipients allowed"));
        }
        self.recipients
            .iter()
            .map(|address| {
                mailbox(address).ok_or_else(|| format!("invalid email address: {address}"))
            })
            .collect()
    }

    pub fn send(&self, message: &Message) -> anyhow::Result<()> {
        let mail = Mail::from(message);
        let to = self.mailboxes().map_err(anyhow::Error::msg);
        if !enabled() {
            log(&to.unwrap_or_default(), &mail.subject, &mail.plain);
            return Ok(());
        }
        let html = mail.page.render(message.email.as_ref(), &message.body)?;
        deliver(to?, None, &mail.subject, mail.plain, html)
    }
}

/// Sends a message about an account, given the way it was before messages had a type.
pub fn send(config: &Value, message: &Value) -> anyhow::Result<()> {
    Config::deserialize(config)?.send(&Message::deserialize(message)?)
}

/// Mails a message to one address, after the answer: how long it takes would tell whether there is
/// an account.
pub fn send_later(email: &str, message: Value) {
    let recipients = json!({"recipients": [email]});
    unwind::detached(move || {
        if let Err(error) = send(&recipients, &message) {
            monitoring::log(&format!("Failed to send email: {error}"));
        }
    });
}

/// Sends an email that somebody else wrote.
pub fn send_raw(
    to: &[&str],
    subject: &str,
    html: &str,
    plain: &str,
    reply_to: Option<&str>,
) -> anyhow::Result<()> {
    let to = to
        .iter()
        .map(|address| {
            mailbox(address).with_context(|| format!("invalid email address: {address}"))
        })
        .collect::<anyhow::Result<Vec<_>>>();
    if !enabled() {
        log(&to.unwrap_or_default(), subject, plain);
        return Ok(());
    }
    let reply_to = reply_to
        .map(|address| mailbox(address).context("invalid reply address"))
        .transpose()?;
    deliver(to?, reply_to, subject, plain.into(), html.into())
}

/// A message as an email words it.
pub struct Mail {
    pub subject: String,
    pub plain: String,
    pub page: Page,
}

impl From<&Message> for Mail {
    fn from(message: &Message) -> Self {
        let title = &message.subject;
        let badge = message.severity.as_str().to_uppercase();
        let subject = match message.severity {
            Severity::Unset => title.clone(),
            _ => format!("[{badge}] {title}"),
        };
        let mut url = message.url.clone();
        if url.starts_with('/') {
            url.insert_str(0, &origin::public());
        }
        let mut plain = message.body.trim_end_matches('\n').to_owned();
        if !url.is_empty() && !plain.contains(&url) {
            plain.push_str(&format!("\n\n{url}"));
        }
        let mut footer = String::new();
        if message.rule_type != "test" && !message.rule_name.is_empty() {
            footer = fired_by(&message.rule_name);
            plain.push_str(&format!("\n\n{footer}"));
        }
        Self {
            subject,
            plain,
            page: Page {
                title: title.clone(),
                severity: message.severity,
                url,
                footer,
            },
        }
    }
}

fn fired_by(rule: &str) -> String {
    format!("You are receiving this because the notification rule {rule:?} fired.")
}

fn mailbox(address: &str) -> Option<Mailbox> {
    let one_line = !address.contains(['\n', '\r']);
    address.parse().ok().filter(|_| one_line)
}

fn setting(name: &str) -> String {
    env::var(name).unwrap_or_default()
}

fn enabled() -> bool {
    setting("SMTP_ENABLED") == "true"
}

/// Without a relay the email is only written down, and not where others can read it: it may hold a
/// link that resets a password.
fn log(to: &[Mailbox], subject: &str, plain: &str) {
    let to: Vec<String> = to.iter().map(|to| to.email.to_string()).collect();
    monitoring::log_local(&format!(
        "[EMAIL LOG] To: {}\nSubject: {subject}\nBody:\n{plain}",
        to.join(", ")
    ));
}

fn deliver(
    to: Vec<Mailbox>,
    reply_to: Option<Mailbox>,
    subject: &str,
    plain: String,
    html: String,
) -> anyhow::Result<()> {
    ensure!(!to.is_empty(), "at least one recipient is required");
    let mut email = lettre::Message::builder()
        .from(setting("SMTP_FROM").parse()?)
        .subject(subject);
    for address in to {
        email = email.to(address);
    }
    if let Some(address) = reply_to {
        email = email.reply_to(address);
    }
    let email = email.multipart(
        MultiPart::alternative()
            .singlepart(SinglePart::plain(plain))
            .singlepart(SinglePart::html(html)),
    )?;
    relay()?.send(&email)?;
    Ok(())
}

fn relay() -> anyhow::Result<SmtpTransport> {
    let host = setting("SMTP_HOST");
    let username = setting("SMTP_USERNAME");
    let port = match setting("SMTP_PORT").as_str() {
        "" => 587,
        port => port.parse()?,
    };
    let tls = TlsParameters::new(host.clone())?;
    // A password may travel without TLS only to a relay on this machine.
    let local = matches!(host.as_str(), "localhost" | "127.0.0.1" | "::1");
    let mut relay = SmtpTransport::builder_dangerous(&host)
        .port(port)
        .timeout(Some(TIMEOUT))
        .tls(if username.is_empty() || local {
            Tls::Opportunistic(tls)
        } else {
            Tls::Required(tls)
        });
    if !username.is_empty() {
        relay = relay.credentials(Credentials::new(username, setting("SMTP_PASSWORD")));
    }
    Ok(relay.build())
}
