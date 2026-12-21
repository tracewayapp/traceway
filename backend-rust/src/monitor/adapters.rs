use super::*;
use reqwest::blocking::{Client, Request};
use std::io::Read;

pub fn validate(kind: &str, cfg: &Value) -> Result<()> {
    let required = |field: &str, reason: &str| {
        if text(cfg, field).is_empty() {
            Err(validation(reason))
        } else {
            Ok(())
        }
    };
    match kind {
        "escalation" if number(cfg, "policyId") > 0 => {}
        "slack" => required("webhookUrl", "Slack webhook URL is required")?,
        "webhook" => required("url", "webhook URL is required")?,
        "email" => {
            mail::recipients(cfg).map_err(|s| validation(&s))?;
        }
        "github" => {
            required("token", "GitHub token is required")?;
            required("owner", "GitHub owner is required")?;
            required("repo", "GitHub repo is required")?;
        }
        "telegram" => {
            let token = text(cfg, "botToken").trim();
            if token.is_empty() {
                return Err(validation("Telegram bot token is required"));
            }
            if !token.split_once(':').is_some_and(|(id, secret)| {
                !id.is_empty()
                    && id.bytes().all(|c| c.is_ascii_digit())
                    && !secret.is_empty()
                    && secret
                        .bytes()
                        .all(|c| c.is_ascii_alphanumeric() || matches!(c, b'-' | b'_'))
            }) {
                return Err(validation(
                    "Telegram bot token format looks invalid (expected '<id>:<secret>')",
                ));
            }
            if text(cfg, "chatId").trim().is_empty() {
                return Err(validation("Telegram chat ID is required"));
            }
        }
        "pushover" => {
            required("userKey", "Pushover user key is required")?;
            required("appToken", "Pushover app token is required")?;
            if number(cfg, "priority") == 2 {
                let retry = number(cfg, "retry");
                let expire = number(cfg, "expire");
                if retry < 30 {
                    return Err(validation("Pushover retry must be at least 30 seconds"));
                }
                if !(1..=10800).contains(&expire) {
                    return Err(validation(
                        "Pushover expire must be between 1 and 10800 seconds",
                    ));
                }
                if retry >= expire {
                    return Err(validation(&format!(
                        "Pushover retry ({retry}s) must be less than expire ({expire}s)"
                    )));
                }
            }
        }
        _ => {
            return Err(validation(
                "Channel type must be one of: email, webhook, slack, github, pushover, telegram, escalation.",
            ));
        }
    }
    Ok(())
}
fn fields(kind: &str) -> Option<(&'static str, gobind::Fields)> {
    use gobind::Go::{Dict, Flag, Int, Text, Texts};
    Some(match kind {
        "email" => ("EmailAdapter", &[("recipients", Texts)]),
        "webhook" => (
            "WebhookAdapter",
            &[
                ("url", Text),
                ("method", Text),
                ("headers", Dict),
                ("secret", Text),
            ],
        ),
        "slack" => (
            "SlackAdapter",
            &[("webhookUrl", Text), ("channel", Text), ("username", Text)],
        ),
        "github" => (
            "GitHubAdapter",
            &[
                ("token", Text),
                ("owner", Text),
                ("repo", Text),
                ("labels", Texts),
            ],
        ),
        "pushover" => (
            "PushoverAdapter",
            &[
                ("userKey", Text),
                ("appToken", Text),
                ("device", Text),
                ("priority", Int),
                ("retry", Int),
                ("expire", Int),
                ("sound", Text),
                ("ttl", Int),
                ("html", Flag),
                ("callback", Text),
            ],
        ),
        "telegram" => ("TelegramAdapter", &[("botToken", Text), ("chatId", Text)]),
        "sms" => ("SmsAdapter", &[("phoneNumber", Text)]),
        _ => return None,
    })
}
/// The adapter struct Go's NewAdapter decodes from the config as sent, or its 422.
pub fn decode(kind: &str, raw: Option<&str>) -> Result {
    let Some((owner, fields)) = fields(kind) else {
        return Ok(Value::Null);
    };
    let reason = match raw {
        None => "unexpected end of JSON input".into(),
        Some(raw) => {
            match gobind::unmarshal(
                raw.as_bytes(),
                owner,
                &format!("notifications.{owner}"),
                fields,
            ) {
                Ok(view) => return Ok(view),
                Err(reason) => reason,
            }
        }
    };
    Err(validation(&format!("invalid {kind} config: {reason}")))
}
// A stored config read the way Go decodes it before sending.
fn view(kind: &str, cfg: &Value) -> Value {
    match decode(kind, Some(&cfg.to_string())) {
        Ok(view) if view.is_object() => view,
        _ => cfg.clone(),
    }
}
fn limit(s: &str, n: usize) -> String {
    if s.chars().count() > n {
        s.chars().take(n - 1).collect::<String>() + "…"
    } else {
        s.into()
    }
}
fn request(client: &Client, kind: &str, cfg: &Value, msg: &Value) -> anyhow::Result<Request> {
    let subject = text(msg, "Subject");
    let body = text(msg, "Body");
    let link = text(msg, "URL");
    let absolute = link.starts_with("https://") || link.starts_with("http://");
    let recovered = msg["Recovered"] == true;
    let now = Utc::now().timestamp();
    let request = match kind {
        "sms" => return paging::sms::request(client, cfg, msg),
        "slack" => {
            let color = match text(msg, "Severity") {
                _ if recovered => "#4CAF50",
                "warning" => "#FF9800",
                "critical" => "#F44336",
                _ => "#2196F3",
            };
            let mut item = json!({"color":color,"title":subject,"text":body,"footer":"Traceway Alerts","ts":now});
            if absolute {
                item["title_link"] = json!(link)
            }
            let username = match text(cfg, "username") {
                "" => "Traceway",
                other => other,
            };
            let mut payload = json!({"username":username,"attachments":[item]});
            if !text(cfg, "channel").is_empty() {
                payload["channel"] = cfg["channel"].clone()
            }
            client.post(text(cfg, "webhookUrl")).json(&payload)
        }
        "github" => {
            let mut url = url::Url::parse("https://api.github.com/repos")?;
            url.path_segments_mut().unwrap().extend([
                text(cfg, "owner"),
                text(cfg, "repo"),
                "issues",
            ]);
            let mut details = body.to_owned();
            if absolute && !body.contains(link) {
                details.push_str(&format!("\n\n[View in Traceway]({link})"))
            }
            let mut payload = json!({"title":subject.chars().take(256).collect::<String>(),"body":details.chars().take(65536).collect::<String>()});
            if cfg["labels"].as_array().is_some_and(|a| !a.is_empty()) {
                payload["labels"] = cfg["labels"].clone()
            }
            client
                .post(url)
                .bearer_auth(text(cfg, "token"))
                .header("Accept", "application/vnd.github+json")
                .json(&payload)
        }
        "telegram" => {
            let url = format!(
                "https://api.telegram.org/bot{}/sendMessage",
                text(cfg, "botToken").trim()
            );
            let footer = if link.is_empty() {
                String::new()
            } else {
                format!("\n\n{link}")
            };
            let mut content = if subject.is_empty() {
                body.to_owned()
            } else {
                format!("{subject}\n\n{body}")
            };
            let n = 4096_usize.saturating_sub(footer.chars().count());
            if content.chars().count() > n {
                let marker = "\n\n[truncated]";
                content = content
                    .chars()
                    .take(n.saturating_sub(marker.len()))
                    .collect::<String>()
                    + marker;
            }
            content.push_str(&footer);
            client.post(url).form(&[
                ("chat_id", text(cfg, "chatId")),
                ("text", &content),
                ("disable_web_page_preview", "true"),
            ])
        }
        "pushover" => {
            let priority = if recovered {
                0
            } else {
                number(cfg, "priority")
            };
            let mut form = vec![
                ("token", text(cfg, "appToken").to_owned()),
                ("user", text(cfg, "userKey").to_owned()),
                ("message", limit(body, 1024)),
                ("priority", priority.to_string()),
                ("timestamp", now.to_string()),
            ];
            if !link.is_empty() {
                form.push(("url", link.to_owned()))
            }
            if !subject.is_empty() {
                form.push(("title", limit(subject, 250)))
            }
            for key in ["device", "sound", "callback"] {
                let v = text(cfg, key);
                if !v.is_empty() && (key != "callback" || priority == 2) {
                    form.push((key, v.to_owned()))
                }
            }
            if cfg["html"] == true {
                form.push(("html", "1".into()))
            }
            if number(cfg, "ttl") > 0 {
                form.push(("ttl", number(cfg, "ttl").to_string()))
            }
            if priority == 2 {
                form.push(("retry", number(cfg, "retry").max(30).to_string()));
                let expire = number(cfg, "expire");
                form.push((
                    "expire",
                    if expire < 1 { 3600 } else { expire.min(10800) }.to_string(),
                ));
            }
            client
                .post("https://api.pushover.net/1/messages.json")
                .header("User-Agent", "Traceway/1.0")
                .form(&form)
        }
        _ => anyhow::bail!("unsupported channel"),
    };
    Ok(request.build().map_err(|e| e.without_url())?)
}

pub struct Failure(pub String, pub bool);
impl From<String> for Failure {
    fn from(reason: String) -> Self {
        Self(reason, false)
    }
}

pub fn send(kind: &str, cfg: &Value, msg: &Value) -> std::result::Result<(), Failure> {
    let cfg = &view(kind, cfg);
    match kind {
        "email" => return mail::send(cfg, msg).map_err(|e| Failure(e.to_string(), false)),
        "webhook" => return delivery::webhook(cfg, msg).map_err(Failure::from),
        "github" if msg["Recovered"] == true => return Ok(()),
        _ => (),
    }
    let client = egress::builder()
        .timeout(Duration::from_secs(10))
        .build()
        .map_err(|e| e.to_string())?;
    let request = request(&client, kind, cfg, msg)
        .map_err(|_| Failure(format!("invalid {kind} request"), true))?;
    let (method, url) = (request.method().clone(), request.url().clone());
    let response = client.execute(request).map_err(|e| {
        let label = match kind {
            "slack" => "Slack",
            "github" => "GitHub",
            "sms" => "twilio",
            "telegram" => "Telegram",
            "pushover" => "Pushover",
            other => other,
        };
        // Slack and Telegram drop the *url.Error, whose URL holds the credential.
        let text = match kind {
            "slack" | "telegram" => super::failure::cause(&e, &url),
            _ => None,
        };
        let text = text.unwrap_or_else(|| {
            let op = method.as_str();
            let op = format!("{}{}", &op[..1], op[1..].to_ascii_lowercase());
            super::failure::describe(e, &op, &url)
        });
        format!("{label} request failed: {text}")
    })?;
    let status = response.status().as_u16();
    let mut bytes = Vec::new();
    // The status says whether it was delivered. A body that breaks off is no reason to send it again,
    // and Telegram's holds the whole message.
    let _ = response.take(1 << 20).read_to_end(&mut bytes);
    let doc: Value = crate::go_json::from_slice(&bytes).unwrap_or_default();
    if kind == "pushover" {
        return pushover(status, &bytes, &doc);
    }
    let (name, ok, permanent) = match kind {
        "sms" => ("Twilio", (200..300).contains(&status), false),
        "slack" => (
            "Slack",
            status == 200,
            matches!(status, 400 | 403 | 404 | 410),
        ),
        "telegram" => (
            "Telegram",
            status == 200 && doc["ok"] == true,
            matches!(status, 400 | 401 | 403 | 404),
        ),
        _ => (
            "GitHub",
            status == 201,
            matches!(status, 400 | 401 | 404 | 410 | 422),
        ),
    };
    if ok {
        return Ok(());
    }
    let mut reason = format!("{name} returned status {status}");
    if kind == "slack"
        && let Ok(detail) = std::str::from_utf8(&bytes)
    {
        let s = detail.trim();
        if (1..=100).contains(&s.len()) && s.bytes().all(|c| c.is_ascii_lowercase() || c == b'_') {
            reason.push_str(&format!(": {s}"))
        }
    }
    Err(Failure(reason, permanent))
}
fn pushover(status: u16, bytes: &[u8], doc: &Value) -> std::result::Result<(), Failure> {
    let texts = |v: &Value| v.is_string() || v.is_null();
    if status == 200 {
        if doc["status"] == 1 && texts(&doc["request"]) {
            return Ok(());
        }
        let body = String::from_utf8_lossy(bytes);
        return Err(format!("Pushover returned unexpected response: {body}").into());
    }
    if status == 429 {
        return Err(String::from("Pushover rate limit exceeded (monthly quota exhausted)").into());
    }
    let errors = doc["errors"].as_array().filter(|v| v.iter().all(texts));
    let reason = match errors {
        Some(v) if !v.is_empty() => {
            let v: Vec<_> = v.iter().map(|v| v.as_str().unwrap_or_default()).collect();
            format!("Pushover returned {status}: {}", v.join("; "))
        }
        _ => format!("Pushover returned status {status}"),
    };
    Err(Failure(reason, status == 400))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn provider_requests() {
        let client = Client::new();
        let msg = json!({"Body":"👋".repeat(5000),"Subject":"x".repeat(300),"URL":"https://example.test/a","Recovered":true});
        let form = |kind, config: &Value| {
            let req = request(&client, kind, config, &msg).unwrap();
            url::form_urlencoded::parse(req.body().unwrap().as_bytes().unwrap())
                .into_owned()
                .collect::<HashMap<_, _>>()
        };
        let telegram = form("telegram", &json!({"botToken":"1:fake"}));
        assert_eq!(telegram["text"].chars().count(), 4096);
        assert!(telegram["text"].ends_with("[truncated]\n\nhttps://example.test/a"));
        let push = form("pushover", &json!({"priority":2,"retry":30,"expire":90}));
        assert_eq!(push["priority"], "0");
        assert!(!push.contains_key("retry"));
        assert_eq!(push["message"].chars().count(), 1024);
        let req = request(
            &client,
            "github",
            &json!({"owner":"o","repo":"r","labels":["urgent"]}),
            &msg,
        )
        .unwrap();
        assert_eq!(req.url().path(), "/repos/o/r/issues");
        let body: Value =
            crate::go_json::from_slice(req.body().unwrap().as_bytes().unwrap()).unwrap();
        assert_eq!(text(&body, "title").len(), 256);
        assert!(text(&body, "body").ends_with("[View in Traceway](https://example.test/a)"));
        assert_eq!(body["labels"][0], "urgent");
    }
}
