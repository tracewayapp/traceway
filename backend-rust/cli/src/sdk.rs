use super::*;
use clap::Subcommand;

#[derive(Subcommand)]
pub enum Command {
    Preview {
        #[arg(long)]
        file: String,
    },
    Rules {
        #[command(subcommand)]
        action: Rules,
    },
}
#[derive(Subcommand)]
pub enum Rules {
    List,
    Create {
        #[arg(long)]
        file: String,
    },
    Update {
        id: String,
        #[arg(long)]
        file: String,
        #[arg(long)]
        expected_updated_at: String,
    },
    Delete {
        id: String,
    },
    Reorder {
        #[arg(required = true)]
        ids: Vec<String>,
    },
}
impl Command {
    pub fn run<const WRITE: bool>(
        &self,
        session: &mut Session,
        args: &Args,
        project: &str,
    ) -> Result {
        let params = [("projectId", project)];
        let base = "sdk-config/rules";
        match self {
            Self::Preview { file } => session.request(
                "sdk-config/preview",
                &params,
                Some(operations::document(file)?),
            ),
            Self::Rules {
                action: Rules::List,
            } => session.request(base, &params, None),
            Self::Rules { action } if WRITE => match action {
                Rules::Create { file } | Rules::Update { file, .. } => {
                    let mut body = rule(file)?;
                    if body["name"].as_str().is_none_or(|s| s.trim().is_empty())
                        || !body["conditions"].is_object()
                        || !body["settings"].is_object()
                    {
                        return Err(usage(
                            "--file must contain name, conditions and settings (use {} for all clients)",
                        ));
                    }
                    let name = quote(body["name"].as_str().unwrap_or_default());
                    let (method, path, summary) = if let Rules::Update {
                        id,
                        expected_updated_at,
                        ..
                    } = action
                    {
                        let id = int_arg(id, "rule id")?;
                        if go_time(expected_updated_at).is_none() {
                            return Err(usage(
                                "--expected-updated-at must be the updatedAt timestamp from rules list",
                            ));
                        }
                        body["expectedUpdatedAt"] = json!(expected_updated_at);
                        (
                            "PUT",
                            format!("{base}/{id}"),
                            format!(
                                "About to update OpAMP rule {name} (id {id}). Settings affect matching clients at their next poll."
                            ),
                        )
                    } else {
                        (
                            "POST",
                            base.into(),
                            format!(
                                "About to create OpAMP rule {name}. Settings affect matching clients at their next poll."
                            ),
                        )
                    };
                    confirm(args, &[summary, marshal(&body)])?;
                    session.method(method, &path, &params, Some(body))
                }
                Rules::Delete { id } => {
                    let id = int_arg(id, "rule id")?;
                    confirm(
                        args,
                        &[format!(
                            "About to delete OpAMP rule {id}. Earlier rules and SDK defaults take over."
                        )],
                    )?;
                    session.method("DELETE", &format!("{base}/{id}"), &params, None)?;
                    Ok(json!({"action":"delete","id":id,"message":"Deleted the OpAMP rule."}))
                }
                Rules::Reorder { ids } => {
                    let ids = ids
                        .iter()
                        .map(|id| int_arg(id, "rule id"))
                        .collect::<Result<Vec<_>>>()?;
                    let listed = ids.iter().map(i64::to_string).collect::<Vec<_>>().join(" ");
                    confirm(
                        args,
                        &[format!(
                            "About to reorder OpAMP rules to [{listed}]. Later matching rules win."
                        )],
                    )?;
                    session.method(
                        "PUT",
                        &format!("{base}/reorder"),
                        &params,
                        Some(json!({"ids":ids})),
                    )?;
                    Ok(json!({"action":"reorder","ids":ids,"message":"Reordered the OpAMP rules."}))
                }
                Rules::List => unreachable!(),
            },
            _ => Err(usage("use traceway-write to edit rules")),
        }
    }
}

fn rule(file: &str) -> Result {
    let body = operations::document(file)?;
    let kind = |v: &Value| match v {
        Value::Null => "null",
        Value::Bool(_) => "bool",
        Value::Number(_) => "number",
        Value::String(_) => "string",
        Value::Array(_) => "array",
        Value::Object(_) => "object",
    };
    let obj = match &body {
        Value::Object(obj) => obj,
        Value::Null => return Ok(body),
        other => {
            return Err(usage(format!(
                "json: cannot unmarshal {} into Go value of type client.SDKConfigRuleInput",
                kind(other)
            )));
        }
    };
    for (key, value) in obj {
        let (field, want) = match key.as_str() {
            "name" | "expectedUpdatedAt" => (key.as_str(), "string"),
            "enabled" => ("enabled", "bool"),
            "conditions" | "settings" => (key.as_str(), "map[string]interface {}"),
            _ => return Err(usage(format!("json: unknown field {}", quote(key)))),
        };
        let kind = kind(value);
        if kind == "null" {
            continue;
        }
        let fits = match want {
            "string" => kind == "string",
            "bool" => kind == "bool",
            _ => kind == "object",
        };
        if !fits {
            return Err(usage(format!(
                "json: cannot unmarshal {kind} into Go struct field SDKConfigRuleInput.{field} of type {want}"
            )));
        }
    }
    Ok(body)
}
fn marshal(body: &Value) -> String {
    let text = |v: &Value| {
        serde_json::to_string(v)
            .unwrap()
            .replace('<', "\\u003c")
            .replace('>', "\\u003e")
            .replace('&', "\\u0026")
    };
    let mut out = format!("{{\"name\":{}", text(&body["name"]));
    if let Some(enabled) = body["enabled"].as_bool() {
        out += &format!(",\"enabled\":{enabled}");
    }
    out += &format!(
        ",\"conditions\":{},\"settings\":{}",
        text(&body["conditions"]),
        text(&body["settings"])
    );
    if let Some(at) = body["expectedUpdatedAt"].as_str().filter(|s| !s.is_empty()) {
        out += &format!(",\"expectedUpdatedAt\":{}", text(&json!(at)));
    }
    out + "}"
}
