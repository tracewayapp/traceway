use super::*;
use hmac::{Hmac, Mac};

pub(super) fn webhook(config: &Value, msg: &Value) -> std::result::Result<(), String> {
    let method = text(config, "method");
    let payload = json!({"subject":msg["Subject"],"body":msg["Body"],"severity":msg["Severity"],
        "ruleName":msg["RuleName"],"ruleType":msg["RuleType"],"url":msg["URL"],
        "timestamp":Utc::now().to_rfc3339_opts(SecondsFormat::Secs,true)});
    let bytes = serde_json::to_vec(&payload).map_err(|e| e.to_string())?;
    let client = reqwest::blocking::Client::builder()
        .timeout(Duration::from_secs(10))
        .no_proxy()
        .redirect(reqwest::redirect::Policy::none())
        .build()
        .map_err(|e| e.to_string())?;
    let mut request = client
        .request(
            if method.is_empty() {
                reqwest::Method::POST
            } else {
                method.parse().map_err(|_| "invalid method")?
            },
            text(config, "url"),
        )
        .header("Content-Type", "application/json");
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
    let status = request
        .body(bytes)
        .send()
        .map_err(|e| e.without_url().to_string())?
        .status();
    if !status.is_success() {
        return Err(format!("webhook returned status {}", status.as_u16()));
    }
    Ok(())
}

pub fn test(channel: &Value) -> Result {
    adapters::send(text(channel,"channelType"),&channel["config"],&json!({"Email":{"Template":"test","Test":{"Target":"notification channel"}},"Subject":"Traceway Test Notification","Body":"This is a test notification from Traceway. If you received this, your notification channel is configured correctly.","RuleName":"Test","RuleType":"test","Severity":"info","URL":""})).map_err(|e|validation(&format!("Test notification failed: {}",e.0)))?;
    Ok(json!({"success":true}))
}

pub(super) struct PageHistory {
    rule: i64,
    channel: String,
    message: Value,
    status: &'static str,
    error: &'static str,
}

impl PageHistory {
    pub(super) fn record(self, app: &App, project: &str) -> Result<()> {
        let msg = &self.message;
        app.store()?.execute(
            "INSERT INTO fired_notifications(project_id,rule_id,rule_type,rule_name,channel_type,channel_name,
             severity,subject,body,status,error_message,url,fired_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
            telemetry::params![project,self.rule,"check_down",text(msg,"RuleName"),"escalation",self.channel,
                text(msg,"Severity"),text(msg,"Subject"),text(msg,"Body"),self.status,self.error,text(msg,"URL"),now()]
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
                PageOutcome::Opened => ("sent", ""),
                PageOutcome::Deduped => ("deduped", ""),
                PageOutcome::MissingPolicy => ("failed", "Escalation policy unavailable"),
                PageOutcome::Recovered => continue,
            };
            history.push(PageHistory {
                rule,
                channel,
                message: msg,
                status,
                error,
            });
            continue;
        }
        tx.execute("INSERT INTO notification_outbox(kind,adapter_type,adapter_config,message,next_attempt_at,rule_id,project_id,channel_name,created_at) VALUES('rule',?,?,?,?,?,?,?,?4)",params![adapter,config,msg,at,rule,project,channel])?;
    }
    Ok(history)
}

pub fn drain(app: &App) -> Result<bool> {
    let claimed = now();
    let cutoff = stamp(Utc::now() - chrono::Duration::minutes(5));
    let entry=app.db()?.query_row("UPDATE notification_outbox SET status='sending',claimed_at=?1,attempts=attempts+1
        WHERE id=(SELECT id FROM notification_outbox WHERE adapter_type IN ('webhook','email','slack','telegram','github','pushover','sms') AND kind IN ('rule','page','verification')
        AND ((status='pending' AND next_attempt_at<=?1) OR (status='sending' AND claimed_at<?2)) ORDER BY next_attempt_at,id LIMIT 1)
        AND ((status='pending' AND next_attempt_at<=?1) OR (status='sending' AND claimed_at<?2))
        RETURNING id,adapter_config,message,attempts,coalesce(project_id,'00000000-0000-0000-0000-000000000000'),coalesce(rule_id,0),channel_name,adapter_type,page_notification_id",
        params![claimed,cutoff],|r|Ok((r.get::<_,i64>(0)?,r.get::<_,Value>(1)?,r.get::<_,Value>(2)?,r.get::<_,usize>(3)?,r.get::<_,String>(4)?,r.get::<_,i64>(5)?,r.get::<_,String>(6)?,r.get::<_,String>(7)?,r.get::<_,Option<i64>>(8)?))).optional()?;
    let Some((id, cfg, msg, attempt, project, rule, channel, adapter, notification)) = entry else {
        return Ok(false);
    };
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
    if changed == 1 && status != "pending" && notification.is_none() && rule != 0 {
        app.store()?.execute("INSERT INTO fired_notifications(project_id,rule_id,rule_type,rule_name,channel_type,channel_name,severity,subject,body,status,error_message,url,fired_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",telemetry::params![project,rule,text(&msg,"RuleType"),text(&msg,"RuleName"),adapter,channel,text(&msg,"Severity"),text(&msg,"Subject"),text(&msg,"Body"),status,error,text(&msg,"URL"),at])?;
    }
    Ok(true)
}
