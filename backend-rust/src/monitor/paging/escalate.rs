use super::*;
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use std::collections::BTreeSet;

pub fn page_key(rule: i64, token: &str) -> String {
    let full = format!("{rule}|{token}");
    if full.len() <= 300 {
        full
    } else {
        format!("{rule}|{}", &auth::hash(token)[..32])
    }
}

pub enum PageOutcome {
    Opened,
    Deduped,
    Recovered,
    MissingPolicy(String),
}

pub fn urgency(policy: &str, severity: &str) -> &'static str {
    match policy {
        "high" => "high",
        "low" => "low",
        _ if matches!(severity, "" | "critical") => "high",
        _ => "low",
    }
}

pub fn trigger(
    tx: &Connection,
    project: &str,
    rule: i64,
    config: &str,
    msg: &Value,
) -> Result<PageOutcome> {
    let key = page_key(rule, text(msg, "DedupToken"));
    if msg["Recovered"] == true {
        if let Some(page) = tx
            .query_row(
                "SELECT id FROM pages WHERE dedup_key=? AND project_id=? AND status<>'resolved'",
                params![key, project],
                |r| r.get(0),
            )
            .optional()?
        {
            pages::change(tx, page, None, "", true)?;
        }
        return Ok(PageOutcome::Recovered);
    }
    let at = now();
    // A repeat fire joins the open page even after its policy is gone, and never restarts the escalation.
    if tx.execute(
        "UPDATE pages SET event_count=event_count+1,last_event_at=?,updated_at=?1 WHERE dedup_key=? AND status<>'resolved'",
        params![at, key],
    )? > 0
    {
        return Ok(PageOutcome::Deduped);
    }
    let policy = crate::go_json::from_str::<Value>(config)
        .map(|cfg| number(&cfg, "policyId"))
        .unwrap_or_default();
    if policy == 0 {
        return Ok(PageOutcome::MissingPolicy(
            "escalation channel config has no policyId".into(),
        ));
    }
    let Some((org, definition)) = tx
        .query_row(
            "SELECT organization_id,definition FROM escalation_policies WHERE id=?",
            [policy],
            |r| {
                Ok((
                    r.get::<_, i64>(0)?,
                    r.get::<_, crate::go_json::Column>(1).map(|c| c.0)?,
                ))
            },
        )
        .optional()?
    else {
        return Ok(PageOutcome::MissingPolicy(format!(
            "escalation policy {policy} not found"
        )));
    };
    if !tx
        .prepare("SELECT 1 FROM projects WHERE id=? AND organization_id=?")?
        .exists(params![project, org])?
    {
        return Ok(PageOutcome::MissingPolicy(format!(
            "escalation policy {policy} does not belong to the project's organization"
        )));
    }
    let urgency = urgency(text(&definition, "urgency"), text(msg, "Severity"));
    let (count, page): (i64, i64) = tx.query_row("INSERT INTO pages(organization_id,project_id,policy_id,policy_snapshot,rule_id,rule_name,rule_type,subject,body,url,severity,urgency,dedup_key,last_event_at,next_escalation_at,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?14,?14,?14) ON CONFLICT(dedup_key) WHERE status<>'resolved' DO UPDATE SET event_count=pages.event_count+1,last_event_at=excluded.last_event_at,updated_at=excluded.updated_at RETURNING event_count,id",
        params![org,project,policy,definition,rule,text(msg,"RuleName"),text(msg,"RuleType"),text(msg,"Subject"),text(msg,"Body"),text(msg,"URL"),text(msg,"Severity"),urgency,key,at],|row| Ok((row.get(0)?, row.get(1)?)))?;
    Ok(if count == 1 {
        ext::alert_fired(tx, project, rule, &format!("page-{page}"), msg)?;
        PageOutcome::Opened
    } else {
        PageOutcome::Deduped
    })
}

pub fn test_page(tx: &Connection, project: &str, channel: &Value) -> Result<()> {
    let policy = number(&channel["config"], "policyId");
    let (org,definition)=tx.query_row("SELECT e.organization_id,e.definition FROM escalation_policies e JOIN projects p ON p.organization_id=e.organization_id WHERE p.id=? AND e.id=?",params![project,policy],|r|Ok((r.get::<_,i64>(0)?,r.get::<_, crate::go_json::Column>(1).map(|c| c.0)?))).optional()?.ok_or(validation("An escalation policy is required."))?;
    let urgency = urgency(text(&definition, "urgency"), "info");
    let subject = format!("Test page from channel {:?}", text(channel, "name"));
    let key = format!("test|channel:{}", number(channel, "id"));
    let n=tx.execute("INSERT INTO pages(organization_id,project_id,policy_id,policy_snapshot,rule_name,rule_type,subject,body,url,severity,urgency,dedup_key,last_event_at,next_escalation_at,created_at,updated_at) VALUES(?,?,?,?,'Channel test','test',?,?,'','info',?,?,?9,?9,?9,?9) ON CONFLICT(dedup_key) WHERE status<>'resolved' DO NOTHING",
        params![org,project,policy,definition,subject,"This is a test page sent from the escalation channel test button. Acknowledge or resolve it from the On-Call page.",urgency,key,now()])?;
    if n == 0 {
        return Err(validation(
            "A test page for this channel is still open. Resolve it before testing again.",
        ));
    }
    Ok(())
}

pub fn tick(app: &App) -> Result<bool> {
    let ids = app
        .read()?
        .prepare("SELECT id FROM pages WHERE status='open' AND next_escalation_at<=? ORDER BY next_escalation_at,id")?
        .query_map([now()], |r| r.get::<_, i64>(0))?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    let mut claimed = false;
    // Each page escalates in its own transaction, so one page that cannot be escalated never holds up the rest.
    for id in ids {
        match claim(app, id) {
            Ok(done) => claimed |= done,
            Err(e) => monitoring::capture_error(&format!("failed to escalate page {id}"), &e.1),
        }
    }
    if claimed {
        OUTBOX.notify();
    }
    Ok(claimed)
}

fn claim(app: &App, id: i64) -> Result<bool> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    #[cfg(feature = "pgch")]
    tx.query_row("SELECT pg_advisory_xact_lock(824737002)", [], |_| Ok(()))?;
    let time = Utc::now();
    let at = stamp(time);
    let lock = if cfg!(feature = "pgch") {
        " FOR UPDATE SKIP LOCKED"
    } else {
        ""
    };
    let Some(p) = tx
        .query_row(
            &format!(
                "SELECT * FROM pages WHERE id=? AND status='open' AND next_escalation_at<=?{lock}"
            ),
            params![id, at],
            pages::page,
        )
        .optional()?
    else {
        return Ok(false);
    };
    let level = number(&p, "escalationLevel") + 1;
    let iteration = number(&p, "repeatIteration");
    let def = &p["policySnapshot"];
    let key = number(&p, "id");
    let steps = def["steps"]
        .as_array()
        .map(Vec::as_slice)
        .unwrap_or_default();
    if steps.is_empty() {
        monitoring::capture_ctx(format!(
            "page {key} has an unusable policy snapshot, stopping its escalation"
        ));
    }
    let Some(step) = steps.get(level as usize) else {
        tx.execute(
            "UPDATE pages SET next_escalation_at=NULL,updated_at=? WHERE id=?",
            params![at, key],
        )?;
        tx.commit()?;
        return Ok(true);
    };
    let mut recipients = BTreeSet::new();
    let org = number(&p, "organizationId");
    let dispatch = Dispatch {
        db: &tx,
        base: &origin::public(),
        p: &p,
        time,
        level,
        iteration,
    };
    for target in step["targets"].as_array().into_iter().flatten() {
        let id = number(target, "id");
        match text(target,"type"){
            "user"=>{recipients.insert(id);}
            "team"=>{for user in tx.prepare("SELECT user_id FROM team_members m JOIN teams t ON t.id=m.team_id WHERE t.organization_id=? AND t.id=?")?.query_map([org,id],|r|r.get::<_,i64>(0))?{recipients.insert(user?);}}
            "schedule"=>{if let Some(user)=schedules::active(&tx,org,id,time)?{recipients.insert(user);}}
            "channel"=>{
                let channel=tx.query_row("SELECT c.channel_type,c.config,c.name FROM notification_channels c JOIN projects p ON p.id=c.project_id WHERE p.organization_id=? AND c.id=? AND c.channel_type<>'escalation'",[org,id],|r|Ok((r.get::<_,String>(0)?,r.get::<_, crate::go_json::Column>(1).map(|c| c.0)?,r.get::<_,String>(2)?))).optional()?;
                if let Some((kind,cfg,name))=channel{dispatch.queue(None,&format!("Channel: {name}"),"channel",&kind,&cfg,0)?}
            }
            _=>{}
        }
    }
    for user in recipients {
        if let Some((email,name))=tx.query_row("SELECT u.email,u.name FROM users u JOIN organization_users m ON m.user_id=u.id WHERE m.organization_id=? AND u.id=?",[org,user],|r|Ok((r.get::<_,String>(0)?,r.get::<_,String>(1)?))).optional()?{
            let methods=contacts::methods(&tx,user)?.into_iter().map(|mut m|{let to=contacts::target(&m,&email,&name);contacts::prepare(&mut m,&email);m["target"]=json!(to);m}).filter(|m|m["verified"]==true&&m["enabled"]==true&&(m["methodType"]!="sms"||sms::enabled())).collect::<Vec<_>>();
            let chain=contacts::chain(&tx,user,text(&p,"urgency"))?;
            let mut scheduled=false;
            let mut offset=0;
            for (index,step) in chain.iter().enumerate(){
                if let Some(m)=methods.iter().find(|m|m["id"]==step["contactMethodId"]){
                    if index>0 && !scheduled{offset=number(step,"delayMinutes")}
                    let kind=text(m,"methodType");
                    let delay=number(step,"delayMinutes")-offset;
                    let mut target=text(m,"target").to_owned();
                    if delay>0{target.push_str(&format!(", +{delay}m"))}
                    dispatch.queue(Some(user),&target,kind,kind,&m["config"],delay)?;
                    scheduled=true;
                }
            }
            if !scheduled{
                if methods.is_empty(){dispatch.queue(Some(user),&format!("{email} (email)"),"email","email",&json!({"recipients":[email]}),0)?}
                for m in methods{let kind=text(&m,"methodType");dispatch.queue(Some(user),text(&m,"target"),kind,kind,&m["config"],0)?}
            }
        }
    }
    let next = stamp(time + chrono::Duration::minutes(number(step, "delayMinutes").clamp(1, 1440)));
    let (progress, repeat, due) = if steps.get(level as usize + 1).is_some() {
        (level, iteration, Some(next))
    } else if iteration < number(def, "repeatCount") {
        (-1, iteration + 1, Some(next))
    } else {
        (level, iteration, None)
    };
    tx.execute("UPDATE pages SET escalation_level=?,repeat_iteration=?,next_escalation_at=?,last_escalated_at=?,updated_at=?4 WHERE id=?5",params![progress,repeat,due,at,key])?;
    tx.commit()?;
    Ok(true)
}

struct Dispatch<'a> {
    db: &'a Connection,
    base: &'a str,
    p: &'a Value,
    time: DateTime<Utc>,
    level: i64,
    iteration: i64,
}
impl Dispatch<'_> {
    fn queue(
        &self,
        user: Option<i64>,
        target: &str,
        method: &str,
        kind: &str,
        cfg: &Value,
        delay: i64,
    ) -> Result<()> {
        let at = stamp(self.time);
        let due = stamp(self.time + chrono::Duration::minutes(delay.clamp(0, 120)));
        let p = self.p;
        let key = number(p, "id");
        let target = &target[..target.floor_char_boundary(300)];
        // People get their own acknowledge link; a shared channel gets the dashboard, so an ack is attributed.
        let (url, hash) = if user.is_some() {
            let mut bytes = [0u8; 32];
            openssl::rand::rand_bytes(&mut bytes).map_err(internal)?;
            let token = format!("twk_{}", URL_SAFE_NO_PAD.encode(bytes));
            (format!("{}/ack/{token}", self.base), auth::hash(&token))
        } else {
            (
                format!(
                    "{}/on-call?page={key}&projectId={}",
                    self.base,
                    text(p, "projectId")
                ),
                String::new(),
            )
        };
        let notification:i64=self.db.query_row("INSERT INTO page_notifications(page_id,level,iteration,user_id,target_desc,method_type,scheduled_for,created_at,ack_token_hash) VALUES(?,?,?,?,?,?,?,?,?) RETURNING id",
            params![key,self.level,self.iteration,user,target,method,due,at,hash],|r|r.get(0))?;
        let msg = page_message(p, self.level, &url);
        self.db.execute("INSERT INTO notification_outbox(kind,adapter_type,adapter_config,message,next_attempt_at,created_at,cancel_key,page_notification_id) VALUES('page',?,?,?,?,?,?,?)",
            params![kind,cfg,msg,due,at,format!("page:{key}"),notification])?;
        Ok(())
    }
}

fn page_message(p: &Value, level: i64, url: &str) -> Value {
    let escalation = if level > 0 { level + 1 } else { 0 };
    let prefix = if level > 0 {
        format!("[Page - escalation L{escalation}] ")
    } else {
        "[Page] ".to_owned()
    };
    let mut body = text(p, "body").to_owned();
    if !body.is_empty() {
        body.push_str("\n\n");
    }
    body.push_str(&format!("Acknowledge this page: {url}"));
    let severity = match text(p, "severity") {
        "" => "critical",
        s => s,
    };
    json!({"Subject":format!("{prefix}{}",text(p,"subject")),"Body":body,"Severity":severity,"RuleName":p["ruleName"],"RuleType":p["ruleType"],"URL":url,
        "Email":{"Template":"page","Page":{"BodyText":p["body"],"RuleName":p["ruleName"],"EventCount":p["eventCount"],"EscalationLevel":escalation}}})
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn page_messages_follow_the_escalation_level() {
        let page = json!({"subject":"[Orders] New error: E","body":"A new error","severity":"","ruleName":"Errors","eventCount":2});
        let first = page_message(&page, 0, "https://x/ack/twk_a");
        assert_eq!(first["Subject"], "[Page] [Orders] New error: E");
        assert_eq!(
            first["Body"],
            "A new error\n\nAcknowledge this page: https://x/ack/twk_a"
        );
        assert_eq!(first["Severity"], "critical");
        assert_eq!(first["Email"]["Page"]["BodyText"], "A new error");
        assert_eq!(first["Email"]["Page"]["EscalationLevel"], 0);
        let second = page_message(&page, 1, "u");
        assert_eq!(
            second["Subject"],
            "[Page - escalation L2] [Orders] New error: E"
        );
        assert_eq!(second["Email"]["Page"]["EscalationLevel"], 2);
    }
    #[test]
    fn empty_severity_pages_with_high_urgency() {
        assert_eq!(urgency("", ""), "high");
        assert_eq!(urgency("auto", "critical"), "high");
        assert_eq!(urgency("", "warning"), "low");
        assert_eq!(urgency("low", "critical"), "low");
        assert_eq!(urgency("high", "info"), "high");
    }
}
