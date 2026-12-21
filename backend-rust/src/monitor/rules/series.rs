use super::*;

const LIMIT: usize = 50;
const DASHBOARDS: &str = "/dashboards?preset=60m";

pub(super) struct Observation {
    pub label: String,
    pub sample: Option<f64>,
    pub breached: bool,
}

struct Open {
    token: String,
    last: DateTime<Utc>,
    silent: Option<DateTime<Utc>>,
}

fn open_alerts(db: &Connection, rule: i64) -> Result<Vec<Open>> {
    let mut stmt = db.prepare("SELECT token,coalesce(last_notified_at,since),silent_since FROM notification_rule_firing WHERE rule_id=? ORDER BY token")?;
    let mut rows = stmt.query([rule])?;
    let mut open = Vec::new();
    while let Some(row) = rows.next()? {
        open.push(Open {
            token: row.get(0)?,
            last: date(&display_date(row.get(1)?))?,
            silent: row
                .get::<_, Option<String>>(2)?
                .map(display_date)
                .as_deref()
                .map(date)
                .transpose()?,
        });
    }
    Ok(open)
}

enum Notice {
    Reading(f64),
    Recovery(f64),
    Silent,
    Overflow(usize),
    Clear,
}

fn message(rule: &Rule, key: &str, notice: Notice) -> Value {
    let cfg = &rule.cfg;
    let name = text(cfg, "metricName");
    let threshold = value(cfg, "thresholdValue");
    let limit = format!("{} {threshold:.2}", text(cfg, "operator"));
    let minutes = positive(cfg, "lookbackMinutes", 5);
    let window = poll::phrase(minutes);
    let aggregation = match text(cfg, "aggregation") {
        "" => "avg",
        s => s,
    };
    let recovery = matches!(notice, Notice::Recovery(_) | Notice::Silent | Notice::Clear);
    let critical = matches!(notice,Notice::Reading(v) if (v-threshold).abs()>threshold*0.2);
    let mut alert = json!({"ProjectName":rule.project_name,"ScopeLabel":"Metric","Scope":key,"Threshold":limit,"WindowMins":minutes});
    let (subject, body) = match notice {
        Notice::Reading(v) | Notice::Recovery(v) => {
            alert["Observed"] = json!(format!("{aggregation} {v:.2}"));
            let (status, qualifier) = if recovery {
                ("recovered:", " no longer")
            } else {
                ("is", "")
            };
            (
                format!("Metric {key} {status} {v:.2} (threshold: {limit})"),
                format!(
                    "The metric {key} has a {aggregation} of {v:.2} over the last {window} which{qualifier} violates the threshold {limit}."
                ),
            )
        }
        Notice::Silent => {
            alert = json!({"ProjectName":rule.project_name,"ScopeLabel":"Metric","Scope":key});
            (
                format!("Metric {key} stopped reporting, alert closed"),
                format!(
                    "The metric {key} has reported no data for over an hour while the metric's other series still report, so its alert is closed."
                ),
            )
        }
        Notice::Overflow(n) => {
            alert["Scope"] = json!(name);
            alert["Observed"] = json!(format!("{n} more series"));
            (
                format!("Metric {name}: {n} more series breach the threshold ({limit})"),
                format!(
                    "{n} more series of the metric {name} violate the threshold {limit} over the last {window}. Group the metric on the metrics page to see them."
                ),
            )
        }
        Notice::Clear => {
            alert["Scope"] = json!(name);
            (
                format!("Metric {name} recovered: no series breaches the threshold ({limit})"),
                format!(
                    "No series of the metric {name} violates the threshold {limit} over the last {window}."
                ),
            )
        }
    };
    let mut msg = rule.message(subject, DASHBOARDS, key, critical);
    alert["Headline"] = json!(body);
    msg["Email"]["Alert"] = alert;
    msg["Body"] = json!(body);
    if recovery {
        msg["Severity"] = json!("info");
        msg["Recovered"] = json!(true);
    }
    msg
}

pub(super) fn evaluate(
    app: &App,
    rule: &Rule,
    observations: Vec<Observation>,
    truncated: bool,
) -> Result<()> {
    if array(&rule.cfg, "groupBy").is_empty() {
        if let Some(s) = observations.iter().find(|s| s.breached) {
            rule.fire(
                app,
                message(rule, &s.label, Notice::Reading(s.sample.unwrap())),
            )?;
        }
        return Ok(());
    }
    // Silence is meaningful only while other series of the metric report.
    if observations.is_empty() {
        return Ok(());
    }
    let held = {
        let mut cooldowns = app.issue_cooldowns.guard();
        cooldowns.retain(|_, until| *until > Instant::now());
        cooldowns
            .keys()
            .filter(|(id, _)| *id == rule.id)
            .map(|(_, token)| token.clone())
            .collect::<BTreeSet<_>>()
    };
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let lock = if cfg!(feature = "pgch") {
        " FOR NO KEY UPDATE OF r"
    } else {
        ""
    };
    let sql=format!("SELECT c.channel_type,CAST(c.config AS TEXT),c.name FROM notification_rules r JOIN notification_channels c ON c.id=r.channel_id AND c.project_id=r.project_id
        WHERE r.id=? AND r.updated_at=? AND r.enabled=true AND c.enabled=true AND (r.snoozed_until IS NULL OR r.snoozed_until<=?){lock}");
    let Some((adapter, config, channel)) = tx
        .query_row(&sql, params![rule.id, rule.revision, now()], |row| {
            Ok((
                row.get::<_, String>(0)?,
                row.get::<_, String>(1)?,
                row.get::<_, String>(2)?,
            ))
        })
        .optional()?
    else {
        return Ok(());
    };
    if adapter != rule.adapter || config != rule.config || channel != rule.channel {
        return Ok(());
    }
    let open = open_alerts(&tx, rule.id)?;
    let at = Utc::now();
    let time = stamp(at);
    let seconds = rule.cooldown.max(0).saturating_mul(60);
    let cooling = open
        .iter()
        .filter(|o| (at - o.last).num_seconds() < seconds)
        .map(|o| o.token.as_str())
        .collect::<BTreeSet<_>>();
    let mut reported = BTreeMap::new();
    let mut due = vec![];
    let threshold = value(&rule.cfg, "thresholdValue");
    let mut clear = !truncated;
    for s in &observations {
        let token = &s.label;
        let unresolved = s.breached || s.sample.is_none();
        if unresolved {
            clear = false;
            reported.insert(token, None);
        } else {
            reported.entry(token).or_insert(s.sample);
        }
        if s.breached && !cooling.contains(token.as_str()) && !held.contains(token) {
            due.push((token, s.sample.unwrap()));
        }
    }
    due.sort_by(|a, b| (b.1 - threshold).abs().total_cmp(&(a.1 - threshold).abs()));
    let history = std::cell::RefCell::new(Vec::new());
    let fire = |key: &str, notice| -> Result<()> {
        tx.execute("INSERT INTO notification_rule_firing(rule_id,token,page_key,since,last_notified_at)
            VALUES(?,?,?,?,?4) ON CONFLICT(rule_id,page_key) DO UPDATE SET last_notified_at=excluded.last_notified_at,silent_since=NULL",
            params![rule.id,key,paging::page_key(rule.id,key),time])?;
        history
            .borrow_mut()
            .extend(rule.enqueue(&tx, &message(rule, key, notice))?);
        Ok(())
    };
    for (key, v) in due.iter().take(LIMIT) {
        fire(key, Notice::Reading(*v))?;
    }
    let overflow = format!("{}:overflow", text(&rule.cfg, "metricName"));
    if due.len() > LIMIT && !cooling.contains(overflow.as_str()) {
        fire(&overflow, Notice::Overflow(due.len() - LIMIT))?;
    }
    let mut closed = 0;
    for old in &open {
        let key = &old.token;
        let sample = reported.get(key);
        let notice = if key == &overflow {
            if !clear {
                continue;
            }
            Notice::Clear
        } else if let Some(sample) = sample {
            if let Some(v) = sample
                && closed < LIMIT
            {
                Notice::Recovery(*v)
            } else {
                if old.silent.is_some() {
                    tx.execute("UPDATE notification_rule_firing SET silent_since=NULL WHERE rule_id=? AND token=?",params![rule.id,key])?;
                }
                continue;
            }
        } else {
            if truncated {
                continue;
            }
            let Some(since) = old.silent else {
                tx.execute("UPDATE notification_rule_firing SET silent_since=? WHERE rule_id=? AND token=?",params![time,rule.id,key])?;
                continue;
            };
            if at - since < Delta::hours(1) || closed >= LIMIT {
                continue;
            }
            Notice::Silent
        };
        if tx.execute(
            "DELETE FROM notification_rule_firing WHERE rule_id=? AND token=?",
            params![rule.id, key],
        )? == 1
        {
            history
                .borrow_mut()
                .extend(rule.enqueue(&tx, &message(rule, key, notice))?);
            if key != &overflow {
                closed += 1;
            }
        }
    }
    let mut history = history.into_inner();
    // A page that cannot open undoes the whole transition, so the next poll tries it again.
    if let Some(i) = history.iter().position(|h| h.status == "failed") {
        drop(tx);
        drop(db);
        return history.swap_remove(i).record(app, &rule.project);
    }
    tx.commit()?;
    drop(db);
    super::super::wake();
    if let Some(until) = Instant::now().checked_add(Duration::from_secs(seconds as u64)) {
        let mut cooldowns = app.issue_cooldowns.guard();
        for (key, _) in due {
            cooldowns.insert((rule.id, key.clone()), until);
        }
    }
    for item in history {
        item.record(app, &rule.project)?;
    }
    Ok(())
}
