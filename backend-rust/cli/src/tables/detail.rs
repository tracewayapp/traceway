use super::*;

fn list(v: &Value) -> &[Value] {
    v.as_array().map(Vec::as_slice).unwrap_or_default()
}

fn info(v: &Value, fields: &[(&str, &str)]) {
    if !v.is_null() {
        for (label, k) in fields {
            println!("{label:<14}{}", cell(v, k))
        }
    }
}

fn trace_id(v: &Value) {
    if let Some(id) = v["traceId"].as_str().filter(|s| !s.is_empty()) {
        println!("TRACE ID:     {id}")
    }
}

pub(super) fn run(result: &Value, task: bool) {
    let v = &result[if task { "task" } else { "endpoint" }];
    let name = if task {
        ("TASK:", "taskName")
    } else {
        ("ENDPOINT:", "endpoint")
    };
    info(
        v,
        &[
            ("ID:", "id"),
            name,
            ("RECORDED AT:", "date"),
            ("DURATION:", "duration"),
        ],
    );
    if !task {
        info(v, &[("STATUS:", "statusCode")])
    }
    info(
        v,
        &[("SERVER:", "serverName"), ("APP VERSION:", "appVersion")],
    );
    trace_id(v);
    let spans = list(&result["spans"]);
    if spans.is_empty() {
        println!("\nSPANS: none")
    } else {
        println!("\nSPANS ({}):", spans.len());
        let mut table = Table::new("NAME|START|DURATION");
        for s in spans {
            let time =
                chrono::DateTime::parse_from_rfc3339(s["startTime"].as_str().unwrap_or_default())
                    .map(|t| t.format("%H:%M:%S%.3f").to_string())
                    .unwrap_or_default();
            table
                .0
                .push(vec![cell(s, "name"), time, cell(s, "duration")]);
        }
        table.print();
    }
    let issue = &result["exception"];
    if !issue.is_null() {
        println!(
            "\nLINKED EXCEPTION ({}):\n{}",
            cell(issue, "exceptionHash"),
            cell(issue, "stackTrace")
        )
    }
    let messages = list(&result["messages"]);
    if !messages.is_empty() {
        println!("\nMESSAGES ({}):", messages.len());
        for m in messages {
            println!("  - {}", cell(m, "stackTrace"))
        }
    }
}

pub(super) fn trace(v: &Value) {
    let nodes = list(&v["nodes"]);
    println!(
        "DISTRIBUTED TRACE: {}\nNODES ({}):",
        cell(v, "traceId"),
        nodes.len()
    );
    let mut table = Table::new("PROJECT|TYPE|NAME|ERROR|GRAPH");
    for node in nodes {
        let name = [
            ("endpoint", "endpoint"),
            ("task", "taskName"),
            ("aiTrace", "traceName"),
        ]
        .into_iter()
        .find_map(|(k, f)| node[k][f].as_str())
        .unwrap_or("-");
        table.0.push(vec![
            cell(node, "projectName"),
            cell(node, "traceType"),
            name.into(),
            cell(&node["exception"], "exceptionHash"),
            cell(&node["spanGraphStatus"], "state"),
        ]);
    }
    table.print();
}

pub(super) fn session(v: &Value) {
    let s = &v["session"];
    info(
        s,
        &[
            ("ID:", "id"),
            ("STARTED AT:", "startDate"),
            ("DURATION:", "duration"),
            ("SERVER:", "serverName"),
            ("APP VERSION:", "appVersion"),
        ],
    );
    let issues = list(&v["exceptions"]);
    if issues.is_empty() {
        return println!("\nEXCEPTIONS: none");
    }
    println!("\nEXCEPTIONS ({}):", issues.len());
    let mut table = Table::new("ID|RECORDED AT|HASH|FIRST LINE");
    for row in issues {
        table.0.push(
            ["id", "recordedAt", "exceptionHash", "stackTrace"]
                .map(|k| cell(row, k))
                .into(),
        );
    }
    table.print();
}

fn related(v: &Value, width: usize) {
    let e = &v["relatedEntity"];
    if e.is_object() {
        println!(
            "{:<width$}{} {} ({}, recorded {})",
            "RELATED:",
            cell(e, "traceType"),
            cell(e, "name"),
            cell(e, "id"),
            cell(e, "recordedAt")
        );
    }
}

pub(super) fn issue(v: &Value) {
    let g = &v["group"];
    let rows = list(&v["occurrences"]);
    if g.is_object() {
        println!(
            "HASH:        {}\nCOUNT:       {}\nFIRST SEEN:  {}\nLAST SEEN:   {}",
            cell(g, "exceptionHash"),
            cell(g, "count"),
            cell(g, "firstSeen"),
            cell(g, "lastSeen")
        );
        related(v, 13);
        println!(
            "\nSTACK TRACE:\n{}\n\nOCCURRENCES ({}):",
            text(&g["stackTrace"]),
            rows.len()
        );
    }
    let mut table = Table::new("ID|RECORDED AT|SERVER|TRACE TYPE");
    for row in rows {
        table.0.push(
            ["id", "date", "serverName", "traceType"]
                .map(|k| cell(row, k))
                .into(),
        );
    }
    table.print();
}

pub(super) fn occurrence(v: &Value) {
    let e = &v["exception"];
    if e.is_null() {
        return println!("No occurrence returned.");
    }
    info(
        e,
        &[
            ("ID:", "id"),
            ("HASH:", "exceptionHash"),
            ("RECORDED AT:", "date"),
            ("SERVER:", "serverName"),
            ("APP VERSION:", "appVersion"),
            ("TRACE TYPE:", "traceType"),
        ],
    );
    trace_id(e);
    related(v, 14);
    if let Some(s) = v["sessionId"].as_str().or_else(|| e["sessionId"].as_str()) {
        println!("SESSION ID:   {s}")
    }
    println!("\nSTACK TRACE:\n{}", text(&e["stackTrace"]));
}

pub(super) fn ai(v: &Value) {
    let a = &v["aiTrace"];
    if !a.is_null() {
        info(
            a,
            &[
                ("ID:", "id"),
                ("TRACE:", "traceName"),
                ("RECORDED AT:", "date"),
                ("MODEL:", "model"),
                ("PROVIDER:", "provider"),
                ("OPERATION:", "operation"),
            ],
        );
        println!(
            "TOKENS:       {} in / {} out / {} total\nCOST:         {:.6}\nDURATION:     {}",
            cell(a, "inputTokens"),
            cell(a, "outputTokens"),
            cell(a, "totalTokens"),
            a["totalCost"].as_f64().unwrap_or_default(),
            cell(a, "duration")
        );
        trace_id(a);
        if let Some(id) = a["conversationId"].as_str().filter(|s| !s.is_empty()) {
            println!("CONVERSATION: {id}")
        }
        let joined = |k: &str| {
            list(&a[k])
                .iter()
                .filter_map(Value::as_str)
                .collect::<Vec<_>>()
                .join(", ")
        };
        if let Some(n) = a["toolCallCount"].as_u64().filter(|n| *n > 0) {
            println!("TOOL CALLS:   {n} ({})", joined("toolNames"))
        }
        if a["flagged"] == true {
            println!("FLAGGED:      {}", joined("flaggedTerms"))
        }
    }
    if v.get("conversation").is_some() {
        println!("\nCONVERSATION available (use --output json to view).")
    }
}
