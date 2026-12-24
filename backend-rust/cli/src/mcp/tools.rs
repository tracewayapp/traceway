//! The tools: what each one asks of the server's API.
use super::*;

impl Server {
    pub(super) fn tool(&mut self, name: &str, a: &Value) -> Result {
        let project = a["project_id"]
            .as_str()
            .filter(|s| !s.is_empty())
            .unwrap_or(&self.project)
            .to_string();
        let mut query = vec![];
        let org = || {
            a["organization_id"]
                .as_i64()
                .filter(|n| *n > 0)
                .ok_or_else(|| usage("organizationId must be a positive integer"))
        };
        if name == "list_projects" {
            let mut rows = self.request("GET", "projects", &[], None)?;
            for row in rows.as_array_mut().into_iter().flatten() {
                select(row, &["id", "name"])
            }
            let mut v = json!({"projects":rows});
            if !project.is_empty() {
                v["defaultProjectId"] = json!(project)
            }
            return Ok(v);
        }
        if name == "list_organization_members" {
            return self
                .request(
                    "GET",
                    &format!("organizations/{}/members", org()?),
                    &[],
                    None,
                )
                .map(|data| json!({"data":data}));
        }
        if name == "list_personal_access_tokens" {
            return self
                .request("GET", "personal-access-tokens", &[], None)
                .map(|data| json!({"data":data}));
        }
        let write = self.write;
        let no_project = || {
            fail(
                2,
                "no_project",
                format!(
                    "no project selected. Hint: pass project_id (find ids with list_projects) or set a default with '{} projects use <id>' on the host",
                    if write { "traceway-write" } else { "traceway" }
                ),
            )
        };
        let call = &mut |method: &str, path: &str, params: &[(&str, &str)], body| {
            self.request(method, path, params, body)
        };
        if let Some(out) = sre::tool(call, name, a, &project, no_project) {
            return out;
        }
        if let Some(pair) = catalog::operation(name) {
            let scoped = operations::mcp_scoped(pair);
            if scoped && project.is_empty() {
                return Err(no_project());
            }
            let (method, path, body) = operations::mcp(pair, a)?;
            if name == "get_oncall_timeline" {
                query.push(("from", field(a, "from")))
            }
            query.push((
                "projectId",
                if scoped {
                    project.as_str()
                } else {
                    field(a, "project_id")
                },
            ));
            if name == "get_oncall_timeline" {
                query.push(("to", field(a, "to")))
            }
            return self.request(method, &path, &query, body);
        }
        if !matches!(name, "dashboard_library" | "get_trace") {
            if project.is_empty() {
                return Err(no_project());
            }
            query.push(("projectId", project.as_str()))
        }
        let id = || {
            a["id"]
                .as_i64()
                .filter(|n| *n > 0)
                .ok_or_else(|| usage("id must be a positive integer"))
        };
        let page = a["page"].as_i64().filter(|n| *n != 0).unwrap_or(1);
        let size = a["page_size"].as_i64().filter(|n| *n != 0).unwrap_or(20);
        if page < 1 {
            return Err(usage("page must be 1 or greater"));
        }
        if !(1..=100).contains(&size) {
            return Err(usage("page_size must be between 1 and 100"));
        }
        let pagination = json!({"page":page,"pageSize":size});
        let from_range = || Range::from_mcp(a).resolve_mcp();
        let page_str = page.to_string();
        let size_str = size.to_string();
        let mut method = "GET";
        let mut body = None;
        let mut input = camel(a);
        let path: String = match name {
            "list_checks" => "synthetics/checks".into(),
            "list_notification_rules" => "notification-rules".into(),
            "list_dashboards" => "dashboards".into(),
            "dashboard_library" => "dashboards/library".into(),
            "export_dashboard" => format!("dashboards/{}/export", id()?),
            "get_check" => format!("synthetics/checks/{}", id()?),
            "get_page" => format!("pages/{}", id()?),
            "list_sdk_config_rules" => "sdk-config/rules".into(),
            "get_post_mortem" => format!("post-mortems/{}", id()?),
            "get_slow_endpoint_config" => {
                query.push(("endpoint", field(a, "endpoint")));
                "endpoints/slow".into()
            }
            "list_post_mortems" => {
                query.extend([
                    ("page", page_str.as_str()),
                    ("pageSize", size_str.as_str()),
                    ("search", field(a, "search")),
                ]);
                for tag in a["tags"]
                    .as_array()
                    .into_iter()
                    .flatten()
                    .filter_map(Value::as_str)
                {
                    query.push(("tag", tag))
                }
                "post-mortems".into()
            }
            "get_trace"
            | "get_task"
            | "get_ai_trace"
            | "get_endpoint_request"
            | "get_session"
            | "get_exception_occurrence" => {
                let key = field(a, "id");
                if key.is_empty() || !key.bytes().all(|b| b.is_ascii_hexdigit() || b == b'-') {
                    return Err(usage("Invalid id"));
                }
                let base = match name {
                    "get_trace" => "distributed-traces",
                    "get_task" => "tasks",
                    "get_ai_trace" => "ai-traces",
                    "get_endpoint_request" => "endpoints",
                    "get_session" => "sessions",
                    _ => "exception-stack-traces/by-id",
                };
                if name != "get_session" && field(a, "recorded_at").is_empty() {
                    return Err(usage("recorded_at is required"));
                }
                if name == "get_session" && field(a, "started_at").trim().is_empty() {
                    let list = |body| self.request("POST", "sessions", &query, Some(body));
                    let Some(start) = session_start(key, list)? else {
                        return Err(usage(format!(
                            "no session {key} started in the last 30 days: pass started_at for an older session, or check project_id"
                        )));
                    };
                    input["startedAt"] = start;
                }
                input.as_object_mut().unwrap().shift_remove("id");
                body = Some(input);
                format!("{base}/{key}")
            }
            "get_exception" => {
                let hash = field(a, "hash");
                if hash.len() != 16
                    || !hash
                        .bytes()
                        .all(|b| b.is_ascii_hexdigit() && !b.is_ascii_uppercase())
                {
                    return Err(usage("Invalid exception hash"));
                }
                body = Some(json!({"pagination":pagination}));
                format!("exception-stack-traces/{hash}")
            }
            "list_pages" => {
                body = Some(
                    json!({"status":a["status"].as_str().unwrap_or("active"),"pagination":pagination}),
                );
                "pages".into()
            }
            "query_metrics" => {
                let (from, to) = from_range()?;
                let mut items = vec![];
                for item in a["queries"]
                    .as_array()
                    .ok_or_else(|| usage("Missing queries"))?
                {
                    let mut q = camel(item);
                    if let Some(expr) = item["promql"].as_str() {
                        q = json!({"type":"promql","query":expr,"tagFilters":q["tagFilters"]})
                    }
                    items.push(q)
                }
                input["queries"] = json!(items);
                input["from"] = json!(from);
                input["to"] = json!(to);
                body = Some(input);
                "metrics/query".into()
            }
            "discover_metrics" => {
                let (from, to) = from_range()?;
                query.extend([("from", from.as_str()), ("to", to.as_str())]);
                let metric = field(a, "name");
                let tag = field(a, "key");
                if metric.is_empty() != tag.is_empty() {
                    return Err(usage("supply both name and key for tag-value discovery"));
                }
                if !metric.is_empty() {
                    query.extend([("name", metric), ("key", tag)]);
                    return self.request("GET", "metrics/discover/tags", &query, None);
                }
                return self.request("GET", "metrics/discover", &query, None);
            }
            "query_logs"
            | "list_endpoint_requests"
            | "list_endpoints"
            | "endpoints_chart"
            | "list_exceptions"
            | "list_sessions" => {
                let (from, to) = from_range()?;
                input["fromDate"] = json!(from);
                input["toDate"] = json!(to);
                input["pagination"] = pagination;
                let path = match name {
                    "query_logs" => "logs",
                    "list_endpoint_requests" => {
                        query.push(("endpoint", field(a, "endpoint")));
                        "endpoints/endpoint"
                    }
                    "list_endpoints" => "endpoints/grouped",
                    "endpoints_chart" => "endpoints/chart",
                    "list_sessions" => "sessions",
                    _ => {
                        input["orderBy"] = json!(match field(a, "order_by") {
                            "firstSeen" => "first_seen",
                            "count" => "count",
                            _ => "last_seen",
                        });
                        "exception-stack-traces"
                    }
                };
                body = Some(input);
                path.into()
            }
            "preview_sdk_config" => {
                body = Some(input);
                "sdk-config/preview".into()
            }
            "reorder_sdk_config_rules" => {
                if a["ids"]
                    .as_array()
                    .is_some_and(|ids| ids.iter().any(|id| id.as_i64().is_none_or(|n| n < 1)))
                {
                    return Err(usage("ids must be a positive integer"));
                }
                method = "PUT";
                body = Some(input);
                "sdk-config/rules/reorder".into()
            }
            "delete_sdk_config_rule" => {
                method = "DELETE";
                format!("sdk-config/rules/{}", id()?)
            }
            "update_sdk_config_rule" => {
                let id = id()?;
                sdk_rule(a)?;
                chrono::DateTime::parse_from_rfc3339(field(&input,"expectedUpdatedAt"))
                    .map_err(|_| usage("expected_updated_at must be the updatedAt timestamp from list_sdk_config_rules"))?;
                input.as_object_mut().unwrap().shift_remove("id");
                method = "PUT";
                body = Some(input);
                format!("sdk-config/rules/{id}")
            }
            "update_post_mortem" => {
                let path = format!("post-mortems/{}", id()?);
                if !a["content_md"].is_null() && field(a, "expected_updated_at").is_empty() {
                    return Err(usage(
                        "content_md replaces the whole body, so expected_updated_at is required: pass the updatedAt from the get_post_mortem your revision is based on",
                    ));
                }
                if a["unlink_incident"] == true
                    && a["incident_id"].as_i64().is_some_and(|id| id > 0)
                {
                    return Err(usage("pass incident_id or unlink_incident, not both"));
                }
                let mut doc = self.request("GET", &path, &query, None)?;
                post_mortem(&doc)?;
                doc["expectedUpdatedAt"] = doc["updatedAt"].clone();
                for (k, v) in input.as_object().unwrap() {
                    doc[k] = v.clone()
                }
                if a["unlink_incident"] == true {
                    doc["incidentId"] = Value::Null
                }
                method = "PUT";
                select(
                    &mut doc,
                    &[
                        "title",
                        "contentMd",
                        "tags",
                        "incidentId",
                        "expectedUpdatedAt",
                    ],
                );
                body = Some(doc);
                path
            }
            "create_dashboard_embed" => {
                let id = id()?;
                let mut stamps = vec![];
                for key in ["from", "to", "expires_at"] {
                    let raw = field(a, key);
                    stamps.push(match raw {
                        "" => None,
                        raw => Some(go_time(raw).ok_or_else(|| {
                            usage(format!(
                                "{key} must be an RFC 3339 timestamp such as 2026-06-23T14:30:00Z"
                            ))
                        })?),
                    })
                }
                let embed = documents::Embed {
                    timeframe: field(a, "timeframe").into(),
                    theme: field(a, "theme").into(),
                    tags: a["tag_filters"].as_object().cloned().unwrap_or_default(),
                    from: stamps[0],
                    to: stamps[1],
                    expires_at: stamps[2],
                    days: a["expires_in_days"].as_i64().unwrap_or_default(),
                };
                body = Some(embed.check()?);
                for (k, _) in embed.query() {
                    query.push((k, field(a, k)))
                }
                format!("dashboards/{id}/embed-token")
            }

            _ => {
                let path = match name {
                    "archive_exceptions" => "exception-stack-traces/archive".into(),
                    "unarchive_exceptions" => "exception-stack-traces/unarchive".into(),
                    "create_read_token" => {
                        let name = field(a, "name").trim();
                        if name.is_empty() {
                            return Err(usage("a token name is required"));
                        }
                        if name.chars().count() > 100 {
                            return Err(usage("the token name must be 100 characters or fewer"));
                        }
                        let days = a["expires_in_days"].as_i64().unwrap_or(0);
                        if !(0..=3650).contains(&days) {
                            return Err(usage(
                                "the expiry must be between 1 and 3650 days, or 0 for none",
                            ));
                        }
                        input = json!({"name":name,"scope":"read"});
                        if days > 0 {
                            input["expiresInDays"] = json!(days)
                        }
                        "personal-access-tokens".into()
                    }
                    "create_post_mortem" if field(a, "title").is_empty() => {
                        return Err(usage("title is required"));
                    }
                    "create_post_mortem" => "post-mortems".into(),
                    "create_sdk_config_rule" => {
                        sdk_rule(a)?;
                        "sdk-config/rules".into()
                    }
                    "import_dashboards" => {
                        let mode = a["mode"]
                            .as_str()
                            .filter(|s| !s.is_empty())
                            .unwrap_or("create");
                        documents::validate_import(&a["data"], mode)?;
                        input["mode"] = json!(mode);
                        "dashboards/import".into()
                    }
                    "set_slow_endpoint" => {
                        if field(a, "endpoint").is_empty() {
                            return Err(usage("endpoint is required"));
                        }
                        "endpoints/slow".into()
                    }
                    "resolve_page" => format!("pages/{}/resolve", id()?),
                    "acknowledge_page" => format!("pages/{}/acknowledge", id()?),
                    "set_notification_rule_enabled" => {
                        format!("notification-rules/{}/toggle", id()?)
                    }
                    "snooze_notification_rule" => {
                        let id = id()?;
                        if a["duration_minutes"].as_i64().is_some_and(|n| n < 0) {
                            return Err(usage("duration_minutes must be 0 or greater"));
                        }
                        format!("notification-rules/{id}/snooze")
                    }
                    "run_check" => format!("synthetics/checks/{}/run", id()?),
                    _ => return Err(usage("Unknown tool")),
                };
                body = Some(input);
                path
            }
        };
        if body.is_some() && method == "GET" {
            method = "POST"
        }
        let mut out = self.request(method, &path, &query, body)?;
        // Older servers toggle unconditionally, even when the requested state already held.
        if name == "set_notification_rule_enabled"
            && out["enabled"].is_boolean()
            && out["enabled"] != a["enabled"]
        {
            out = self.request(method, &path, &query, Some(json!({"enabled":a["enabled"]})))?;
            if out["enabled"].is_boolean() && out["enabled"] != a["enabled"] {
                return Err(fail(
                    7,
                    "server_error",
                    "Alert rule changed concurrently, check its state",
                ));
            }
        }
        match name {
            "acknowledge_page" => out = json!({"status":"acknowledged","id":a["id"]}),
            "resolve_page" => {
                out = json!({"status":"resolved","id":a["id"],"archivedIssue":a["archive_issue"]==true})
            }
            "archive_exceptions" | "unarchive_exceptions" => {
                out = json!({"status":if name=="archive_exceptions"{"archived"}else{"unarchived"},"hashes":a["hashes"]})
            }
            "delete_sdk_config_rule" => out = json!({"status":"deleted","id":a["id"]}),
            "reorder_sdk_config_rules" => out = json!({"status":"reordered","ids":a["ids"]}),
            "set_slow_endpoint" => {
                out = json!({"status":"updated","endpoint":a["endpoint"],"offsetMs":a["offset_ms"]})
            }
            "get_exception_occurrence" => issues::filter(&mut out["exception"]),
            "get_exception" => issues::group(&mut out),
            "get_ai_trace" => ai_detail(&mut out),
            "query_logs" => log_page(&mut out),
            "list_endpoints" => endpoint_page(&mut out),
            "create_dashboard_embed" => {
                out["url"] = json!(format!(
                    "{}{}",
                    self.base.trim_end_matches('/'),
                    field(&out, "embedPath")
                ))
            }
            _ => {}
        }
        Ok(out)
    }
}

fn sdk_rule(a: &Value) -> Result<()> {
    if field(a, "name").trim().is_empty()
        || !a["conditions"].is_object()
        || !a["settings"].is_object()
    {
        return Err(usage(
            "name, conditions and settings are required; use {} conditions for all clients",
        ));
    }
    Ok(())
}
fn camel(a: &Value) -> Value {
    let mut out = json!({});
    for (k, v) in a.as_object().into_iter().flatten() {
        if matches!(k.as_str(), "project_id" | "page" | "page_size" | "since") {
            continue;
        }
        let mut words = k.split('_');
        let mut key = words.next().unwrap().to_string();
        for word in words {
            let mut chars = word.chars();
            if let Some(ch) = chars.next() {
                key.push(ch.to_ascii_uppercase());
                key.push_str(chars.as_str())
            }
        }
        out[key] = v.clone()
    }
    out
}
