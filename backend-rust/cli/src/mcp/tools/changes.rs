//! The tools that change something, which only the write edition has.
use super::{Answer, Scoped, arguments::Arguments};
use crate::{
    commands::{
        access::read_token,
        dashboards::{Embed, import, share},
        opamp::Rule,
        post_mortems,
    },
    error::{Failure, Kind, Result, usage},
};
use serde_json::{Value, json};

pub fn run(name: &str, arguments: &Arguments, project: &mut Scoped, instance: &str) -> Answer {
    let given = arguments.all();
    let answer = match name {
        "acknowledge_page" => {
            let id = arguments.id("id")?;
            project.post(&format!("pages/{id}/acknowledge"), json!({}))?;
            json!({"status": "acknowledged", "id": id})
        }
        "resolve_page" => {
            let id = arguments.id("id")?;
            let archive = arguments.is_true("archive_issue");
            project.post(
                &format!("pages/{id}/resolve"),
                json!({"archiveIssue": archive}),
            )?;
            json!({"status": "resolved", "id": id, "archivedIssue": archive})
        }
        "archive_exceptions" => {
            if given["hashes"].as_array().is_none_or(Vec::is_empty) {
                return Err(usage("hashes must not be empty"));
            }
            project.post("exception-stack-traces/archive", arguments.body().into())?;
            json!({"status": "archived", "hashes": given["hashes"]})
        }
        "unarchive_exceptions" => {
            if given["hashes"].as_array().is_none_or(Vec::is_empty) {
                return Err(usage("hashes must not be empty"));
            }
            project.post("exception-stack-traces/unarchive", arguments.body().into())?;
            json!({"status": "unarchived", "hashes": given["hashes"]})
        }
        "set_slow_endpoint" => {
            let endpoint = arguments.needed("endpoint")?;
            project.post("endpoints/slow", arguments.body().into())?;
            json!({"status": "updated", "endpoint": endpoint, "offsetMs": given["offset_ms"]})
        }
        "run_check" => {
            let id = arguments.id("id")?;
            project.post(&format!("synthetics/checks/{id}/run"), json!({}))?
        }
        "set_notification_rule_enabled" => switch_rule(arguments, project)?,
        "snooze_notification_rule" => {
            let id = arguments.id("id")?;
            if arguments.number("duration_minutes").is_some_and(|n| n < 0) {
                return Err(usage("duration_minutes must be 0 or greater"));
            }
            let path = format!("notification-rules/{id}/snooze");
            project.post(&path, arguments.body().into())?
        }
        "create_read_token" => {
            let days = arguments.number("expires_in_days");
            let body = read_token(arguments.text("name"), days)?;
            project.post("personal-access-tokens", body)?
        }
        "create_post_mortem" => {
            arguments.needed("title")?;
            let mut body = arguments.body();
            if arguments.number("incident_id").is_none_or(|id| id < 0) {
                body.shift_remove("incidentId");
            }
            project.post("post-mortems", body.into())?
        }
        "update_post_mortem" => update_post_mortem(arguments, project)?,
        "import_dashboards" => {
            let mode = match arguments.text("mode") {
                "" => "create",
                mode => mode,
            };
            import::check(&given["data"], mode)?;
            project.post(
                "dashboards/import",
                json!({"mode": mode, "data": given["data"]}),
            )?
        }
        "create_dashboard_embed" => {
            let embed = Embed {
                timeframe: arguments.text("timeframe").into(),
                theme: arguments.text("theme").into(),
                tags: given["tag_filters"]
                    .as_object()
                    .cloned()
                    .unwrap_or_default(),
                from: arguments.time("from")?,
                to: arguments.time("to")?,
                expires_at: arguments.time("expires_at")?,
                days: arguments.number("expires_in_days"),
            };
            share(project, arguments.id("id")?, &embed, instance)?
        }
        "create_sdk_config_rule" => {
            let rule = Rule::read(arguments.body().into())?;
            project.post("sdk-config/rules", rule.body()?)?
        }
        "update_sdk_config_rule" => {
            let id = arguments.id("id")?;
            let mut rule = Rule::read(arguments.body().into())?;
            let body = rule.based_on(arguments.text("expected_updated_at"))?;
            project.put(&format!("sdk-config/rules/{id}"), body)?
        }
        "delete_sdk_config_rule" => {
            let id = arguments.id("id")?;
            project.delete(&format!("sdk-config/rules/{id}"))?;
            json!({"status": "deleted", "id": id})
        }
        "reorder_sdk_config_rules" => {
            let mut ids = given["ids"].as_array().into_iter().flatten();
            if !ids.all(|id| id.as_i64().is_some_and(|id| id > 0)) {
                return Err(usage("ids must be positive integers"));
            }
            project.put("sdk-config/rules/reorder", arguments.body().into())?;
            json!({"status": "reordered", "ids": given["ids"]})
        }
        _ => return Ok(None),
    };
    Ok(Some(answer))
}

/// Turns an alert rule on or off. Servers before the `enabled` field flip the switch whatever is
/// asked, so one that ends up the wrong way is asked again.
fn switch_rule(arguments: &Arguments, project: &mut Scoped) -> Result {
    let path = format!("notification-rules/{}/toggle", arguments.id("id")?);
    let wanted = arguments.is_true("enabled");
    for _ in 0..2 {
        let answer = project.post(&path, json!({"enabled": wanted}))?;
        if answer["enabled"]
            .as_bool()
            .is_none_or(|enabled| enabled == wanted)
        {
            return Ok(answer);
        }
    }
    let message = "the alert rule was changed by someone else meanwhile: check its state";
    Err(Failure::new(Kind::Server, message))
}

fn update_post_mortem(arguments: &Arguments, project: &mut Scoped) -> Result {
    let id = arguments.id("id")?;
    let mut changes = arguments.body();
    if arguments.text("expected_updated_at").is_empty() {
        if changes.contains_key("contentMd") {
            return Err(usage(
                "content_md replaces the whole body, so expected_updated_at is required: pass the updatedAt from the get_post_mortem your revision is based on",
            ));
        }
        changes.shift_remove("expectedUpdatedAt");
    }
    let unlink = arguments.is_true("unlink_incident");
    let links = arguments.number("incident_id").is_some_and(|id| id > 0);
    changes.shift_remove("unlinkIncident");
    if unlink && links {
        return Err(usage("pass incident_id or unlink_incident, not both"));
    } else if unlink {
        changes.insert("incidentId".into(), Value::Null);
    } else if !links {
        changes.shift_remove("incidentId");
    }
    post_mortems::update(project, id, changes)
}
