use super::*;
use hmac::{Hmac, Mac};

const WEBHOOK_REDIRECTS: usize = 3;

fn same_site(host: &str, origin: &str) -> bool {
    let (host, origin) = (host.to_lowercase(), origin.to_lowercase());
    host == origin || host.ends_with(&format!(".{origin}"))
}

// 301, 307 and 308 ask for the payload again elsewhere. A 302 or 303 is the receiver pointing at its
// response (Apps Script), so the payload arrived, unless it upgrades the same site to https.
fn resend_target(status: u16, from: &url::Url, location: Option<&str>) -> Option<url::Url> {
    let next = from.join(location?).ok()?;
    match status {
        301 | 307 | 308 => Some(next),
        302 | 303
            if from.scheme() == "http"
                && next.scheme() == "https"
                && same_site(
                    next.host_str().unwrap_or_default(),
                    from.host_str().unwrap_or_default(),
                ) =>
        {
            Some(next)
        }
        _ => None,
    }
}

pub(super) fn webhook(config: &Value, msg: &Value) -> std::result::Result<(), String> {
    let method = text(config, "method");
    let payload = json!({"subject":msg["Subject"],"body":msg["Body"],"severity":msg["Severity"],
        "ruleName":msg["RuleName"],"ruleType":msg["RuleType"],"url":msg["URL"],
        "timestamp":Utc::now().to_rfc3339_opts(SecondsFormat::Secs,true)});
    let bytes = serde_json::to_vec(&payload).map_err(|e| e.to_string())?;
    // Go's client gives the redirects and the request 30 seconds together.
    let deadline = std::time::Instant::now() + Duration::from_secs(30);
    let client = egress::builder()
        .redirect(reqwest::redirect::Policy::none())
        .build()
        .map_err(|e| e.to_string())?;
    let method = if method.is_empty() {
        reqwest::Method::POST
    } else {
        method.parse().map_err(|_| "invalid method")?
    };
    let origin = url::Url::parse(text(config, "url"))
        .ok()
        .and_then(|u| u.host_str().map(str::to_owned))
        .unwrap_or_default();
    let mut target = text(config, "url").to_owned();
    for redirects in 0.. {
        let mut request = client
            .request(method.clone(), &target)
            .timeout(deadline.saturating_duration_since(std::time::Instant::now()))
            .header("Content-Type", "application/json");
        let url = url::Url::parse(&target).ok();
        let host = url.as_ref().and_then(|u| u.host_str()).unwrap_or_default();
        if !origin.is_empty() && same_site(host, &origin) {
            if let Some(headers) = config["headers"].as_object() {
                for (k, v) in headers {
                    request = request.header(k, v.as_str().unwrap_or_default());
                }
            }
            let secret = text(config, "secret");
            if !secret.is_empty() {
                let mut mac =
                    Hmac::<Sha256>::new_from_slice(secret.as_bytes()).map_err(|e| e.to_string())?;
                mac.update(&bytes);
                request = request.header(
                    "X-Traceway-Signature",
                    format!("sha256={}", hex::encode(mac.finalize().into_bytes())),
                );
            }
        }
        let response = request.body(bytes.clone()).send().map_err(|e| {
            let cause = e
                .url()
                .and_then(|url| super::failure::cause(&e, url))
                .unwrap_or_else(|| e.without_url().to_string());
            format!("webhook request failed: {cause}")
        })?;
        let status = response.status().as_u16();
        if status >= 400 {
            return Err(format!("webhook returned status {status}"));
        }
        let location = response
            .headers()
            .get("location")
            .and_then(|v| v.to_str().ok());
        let Some(next) = url.and_then(|from| resend_target(status, &from, location)) else {
            return Ok(());
        };
        if redirects == WEBHOOK_REDIRECTS {
            return Err(format!(
                "webhook redirected more than {WEBHOOK_REDIRECTS} times"
            ));
        }
        target = next.into();
    }
    Ok(())
}

pub fn test(channel: &Value) -> Result {
    adapters::send(text(channel,"channelType"),&channel["config"],&json!({"Email":{"Template":"test","Test":{"Target":"notification channel"}},"Subject":"Traceway Test Notification","Body":"This is a test notification from Traceway. If you received this, your notification channel is configured correctly.","RuleName":"Test","RuleType":"test","Severity":"info","URL":""})).map_err(|e|validation(&format!("Test notification failed: {}",e.0)))?;
    Ok(json!({"success":true}))
}

pub(super) struct PageHistory {
    pub rule: i64,
    pub kind: String,
    pub channel: String,
    pub message: Value,
    pub status: &'static str,
    pub error: String,
}

impl PageHistory {
    pub(super) fn record(self, app: &App, project: &str) -> Result<()> {
        let msg = &self.message;
        app.store()?.execute(
            "INSERT INTO fired_notifications(project_id,rule_id,rule_type,rule_name,channel_type,channel_name,
             severity,subject,body,status,error_message,url,fired_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
            telemetry::params![project,self.rule,self.kind,text(msg,"RuleName"),"escalation",self.channel,
                text(msg,"Severity"),text(msg,"Subject"),text(msg,"Body"),self.status,&self.error,text(msg,"URL"),now()]
        )?;
        Ok(())
    }
}

pub(super) fn queue(
    tx: &Connection,
    check: &Value,
    base: &str,
    failures: i64,
    error: &str,
) -> Result<Vec<PageHistory>> {
    let mut history = Vec::new();
    let id = number(check, "id");
    let project = text(check, "projectId");
    let name = text(check, "name");
    let at = now();
    let mut rules=tx.prepare("SELECT r.id,r.name,r.severity,c.name,CAST(c.config AS TEXT),p.name,c.channel_type FROM notification_rules r JOIN notification_channels c ON c.id=r.channel_id AND c.project_id=r.project_id JOIN projects p ON p.id=r.project_id WHERE r.project_id=? AND r.rule_type='check_down' AND r.enabled=true AND c.channel_type IN ('webhook','email','slack','telegram','github','pushover','escalation') AND ((c.enabled=true AND (r.snoozed_until IS NULL OR r.snoozed_until<=?))
        OR (c.channel_type='escalation' AND ?=0))")?;
    let mut rows = rules.query(params![project, at, failures])?;
    while let Some(r) = rows.next()? {
        let rule: i64 = r.get(0)?;
        let rule_name: String = r.get(1)?;
        let severity: String = r.get(2)?;
        let channel: String = r.get(3)?;
        let config: String = r.get(4)?;
        let project_name: String = r.get(5)?;
        let (subject, body, level) = if failures == 0 {
            (
                "recovered",
                format!("The synthetic check {name:?} is passing again."),
                "info",
            )
        } else {
            (
                "is down",
                format!(
                    "The synthetic check {name:?} is failing ({failures} consecutive failures).\n\nLast error: {error}"
                ),
                if severity.is_empty() {
                    "critical"
                } else {
                    &severity
                },
            )
        };
        let adapter: String = r.get(6)?;
        let email = json!({"Template":if failures==0{"check_recovered"}else{"check_down"},"Check":{"ProjectName":project_name,"CheckName":name,"ConsecutiveFailures":failures,"LastError":error}});
        let msg = json!({"Subject":format!("[{project_name}] Check {name:?} {subject}"),"Body":body,"Severity":level,
          "RuleName":rule_name,"RuleType":"check_down","URL":format!("{base}/monitors/{id}?projectId={project}"),
          "Email":email,"Recovered":failures==0,"DedupToken":format!("check:{id}")});
        if adapter == "escalation" {
            use paging::PageOutcome;
            let (status, error) = match paging::trigger(tx, project, rule, &config, &msg)? {
                PageOutcome::Opened => ("sent", String::new()),
                PageOutcome::Deduped => ("deduped", String::new()),
                PageOutcome::MissingPolicy(reason) => ("failed", reason),
                PageOutcome::Recovered => continue,
            };
            history.push(PageHistory {
                rule,
                kind: "check_down".into(),
                channel,
                message: msg,
                status,
                error,
            });
            continue;
        }
        notify(tx, project, (rule, &channel), (&adapter, &config), &msg)?;
    }
    Ok(history)
}

/// Queues a rule's notification for its channel, in the transaction that found it due.
pub fn notify(
    tx: &Connection,
    project: &str,
    (rule, channel): (i64, &str),
    (adapter, config): (&str, &str),
    msg: &Value,
) -> Result<()> {
    let id: i64 = tx.query_row(
        "INSERT INTO notification_outbox(kind,adapter_type,adapter_config,message,next_attempt_at,rule_id,project_id,channel_name,created_at) VALUES('rule',?,?,?,?,?,?,?,?4) RETURNING id",
        params![adapter, config, msg, now(), rule, project, channel],
        |r| r.get(0),
    )?;
    let delivery = format!("delivery-{id}");
    ext::alert_fired(tx, project, rule, &delivery, msg)
}

pub fn drain(app: &App) -> Result<bool> {
    let claimed = now();
    let cutoff = stamp(Utc::now() - chrono::Duration::minutes(5));
    let lock = if cfg!(feature = "pgch") {
        " FOR UPDATE SKIP LOCKED"
    } else {
        ""
    };
    let entry=app.db()?.query_row(&format!("UPDATE notification_outbox SET status='sending',claimed_at=?1,attempts=attempts+1
        WHERE id=(SELECT id FROM notification_outbox WHERE adapter_type IN ('webhook','email','slack','telegram','github','pushover','sms') AND kind IN ('rule','page','verification')
        AND ((status='pending' AND next_attempt_at<=?1) OR (status='sending' AND claimed_at<?2)) ORDER BY CASE WHEN kind='page' THEN 0 ELSE 1 END,next_attempt_at,id LIMIT 1{lock})
        AND ((status='pending' AND next_attempt_at<=?1) OR (status='sending' AND claimed_at<?2))
        RETURNING id,adapter_config,message,attempts,coalesce(project_id,'00000000-0000-0000-0000-000000000000'),coalesce(rule_id,0),channel_name,adapter_type,page_notification_id"),
        params![claimed,cutoff],|r|Ok((r.get::<_,i64>(0)?,r.get::<_, crate::go_json::Column>(1).map(|c| c.0)?,r.get::<_, crate::go_json::Column>(2).map(|c| c.0)?,r.get::<_,usize>(3)?,r.get::<_,String>(4)?,r.get::<_,i64>(5)?,r.get::<_,String>(6)?,r.get::<_,String>(7)?,r.get::<_,Option<i64>>(8)?))).optional()?;
    let Some((id, cfg, msg, attempt, project, rule, channel, adapter, notification)) = entry else {
        return Ok(false);
    };
    // More rows may be due: another sender looks while this one waits for its receiver.
    super::OUTBOX.notify();
    let adapters::Failure(error, permanent) = adapters::send(&adapter, &cfg, &msg)
        .err()
        .unwrap_or_else(|| adapters::Failure(String::new(), false));
    let at = now();
    let (status, next) = if error.is_empty() {
        ("sent", at.clone())
    } else if permanent || attempt >= 5 {
        ("failed", at.clone())
    } else {
        (
            "pending",
            stamp(
                Utc::now() + chrono::Duration::minutes([1, 5, 15, 60][attempt.saturating_sub(1)]),
            ),
        )
    };
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let changed=tx.execute("UPDATE notification_outbox SET status=?,next_attempt_at=?,last_error=?,sent_at=?,claimed_at=NULL WHERE id=? AND claimed_at=? AND status='sending'",params![status,next,error,(status!="pending").then_some(&at),id,claimed])?;
    if changed == 1
        && status != "pending"
        && let Some(n) = notification
    {
        tx.execute(
            "UPDATE page_notifications SET status=?,error_msg=?,sent_at=? WHERE id=?",
            params![status, error, at, n],
        )?;
    }
    tx.commit()?;
    drop(db);
    if changed == 1 && status != "pending" {
        if status == "sent" {
            &app.health.sent
        } else {
            &app.health.terminal
        }
        .fetch_add(1, std::sync::atomic::Ordering::Relaxed);
    }
    if changed == 1 && status != "pending" && notification.is_none() && rule != 0 {
        app.store()?.execute("INSERT INTO fired_notifications(project_id,rule_id,rule_type,rule_name,channel_type,channel_name,severity,subject,body,status,error_message,url,fired_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",telemetry::params![project,rule,text(&msg,"RuleType"),text(&msg,"RuleName"),adapter,channel,text(&msg,"Severity"),text(&msg,"Subject"),text(&msg,"Body"),status,error,text(&msg,"URL"),at])?;
    }
    Ok(true)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn webhook_redirects_like_go() {
        let from = url::Url::parse("http://hooks.example.com/a").unwrap();
        let next =
            |status, location| resend_target(status, &from, Some(location)).map(String::from);
        assert_eq!(
            next(307, "/b").as_deref(),
            Some("http://hooks.example.com/b")
        );
        assert_eq!(
            next(301, "https://other.test/").as_deref(),
            Some("https://other.test/")
        );
        assert_eq!(next(302, "/result"), None);
        assert_eq!(next(303, "https://elsewhere.test/"), None);
        assert_eq!(
            next(302, "https://api.hooks.example.com/a").as_deref(),
            Some("https://api.hooks.example.com/a")
        );
        assert_eq!(next(200, "/b"), None);
        assert!(resend_target(308, &from, None).is_none());
        assert!(same_site("A.Example.com", "example.com"));
        assert!(!same_site("badexample.com", "example.com"));
    }
}
