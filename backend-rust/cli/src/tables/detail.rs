//! What a `show` command prints about one thing.
use super::{
    Table,
    cells::{cell, text, time},
    rows,
};
use serde_json::Value;

/// Prints fields of an object under their labels, unless there is no object.
fn labelled(object: &Value, fields: &[(&str, &str)]) {
    if object.is_null() {
        return;
    }
    for (label, field) in fields {
        println!("{label:<14}{}", cell(object, field));
    }
}

fn if_any(label: &str, value: &Value) {
    if let Some(text) = value.as_str().filter(|text| !text.is_empty()) {
        println!("{label:<14}{text}");
    }
}

pub fn endpoint(answer: &Value) {
    let run = &answer["endpoint"];
    labelled(
        run,
        &[
            ("ID:", "id"),
            ("ENDPOINT:", "endpoint"),
            ("RECORDED AT:", "recordedDate"),
            ("DURATION:", "duration"),
            ("STATUS:", "statusCode"),
        ],
    );
    run_details(run, answer);
}

pub fn task(answer: &Value) {
    let run = &answer["task"];
    labelled(
        run,
        &[
            ("ID:", "id"),
            ("TASK:", "taskName"),
            ("RECORDED AT:", "recordedDate"),
            ("DURATION:", "duration"),
        ],
    );
    run_details(run, answer);
}

fn run_details(run: &Value, answer: &Value) {
    labelled(
        run,
        &[("SERVER:", "serverName"), ("APP VERSION:", "appVersion")],
    );
    if_any("TRACE ID:", &run["traceId"]);
    match rows(&answer["spans"]) {
        [] => println!("\nSPANS: none"),
        spans => {
            println!("\nSPANS ({}):", spans.len());
            let mut table = Table::new("NAME|START|DURATION");
            for span in spans {
                table.push(vec![
                    cell(span, "name"),
                    time(&span["startTime"], "%H:%M:%S%.3f"),
                    cell(span, "duration"),
                ]);
            }
            table.print();
        }
    }
    let exception = &answer["exception"];
    if !exception.is_null() {
        println!("\nLINKED EXCEPTION ({}):", cell(exception, "exceptionHash"));
        println!("{}", cell(exception, "stackTrace"));
    }
    let messages = rows(&answer["messages"]);
    if !messages.is_empty() {
        println!("\nMESSAGES ({}):", messages.len());
    }
    for message in messages {
        println!("  - {}", cell(message, "stackTrace"));
    }
}

pub fn trace(answer: &Value) {
    let nodes = rows(&answer["nodes"]);
    println!("DISTRIBUTED TRACE: {}", text(&answer["traceId"]));
    println!("NODES ({}):", nodes.len());
    let mut table = Table::new("PROJECT|TYPE|NAME|ERROR|GRAPH");
    for node in nodes {
        let name = [
            &node["endpoint"]["endpoint"],
            &node["task"]["taskName"],
            &node["aiTrace"]["traceName"],
        ];
        table.push(vec![
            text(&node["projectName"]),
            text(&node["traceType"]),
            name.into_iter()
                .find_map(Value::as_str)
                .unwrap_or("-")
                .into(),
            text(&node["exception"]["exceptionHash"]),
            text(&node["spanGraphStatus"]["state"]),
        ]);
    }
    table.print();
}

pub fn session(answer: &Value) {
    labelled(
        &answer["session"],
        &[
            ("ID:", "id"),
            ("STARTED AT:", "startedDate"),
            ("DURATION:", "duration"),
            ("SERVER:", "serverName"),
            ("APP VERSION:", "appVersion"),
        ],
    );
    let exceptions = rows(&answer["exceptions"]);
    if exceptions.is_empty() {
        return println!("\nEXCEPTIONS: none");
    }
    println!("\nEXCEPTIONS ({}):", exceptions.len());
    let mut table = Table::new("ID|RECORDED AT|HASH|FIRST LINE");
    table.extend(
        exceptions,
        &["id", "recordedAt", "exceptionHash", "stackTrace"],
    );
    table.print();
}

/// The request or task that an exception happened in.
fn related(answer: &Value, width: usize) {
    let run = &answer["relatedEntity"];
    if run.is_object() {
        println!(
            "{:<width$}{} {} ({}, recorded {})",
            "RELATED:",
            text(&run["traceType"]),
            text(&run["name"]),
            text(&run["id"]),
            text(&run["recordedAt"])
        );
    }
}

pub fn issue(answer: &Value) {
    let group = &answer["group"];
    let occurrences = rows(&answer["occurrences"]);
    if group.is_object() {
        println!("HASH:        {}", cell(group, "exceptionHash"));
        println!("COUNT:       {}", cell(group, "count"));
        println!("FIRST SEEN:  {}", cell(group, "firstSeen"));
        println!("LAST SEEN:   {}", cell(group, "lastSeen"));
        related(answer, 13);
        println!("\nSTACK TRACE:\n{}", text(&group["stackTrace"]));
        println!("\nOCCURRENCES ({}):", occurrences.len());
    }
    let mut table = Table::new("ID|RECORDED AT|SERVER|TRACE TYPE");
    table.extend(
        occurrences,
        &["id", "recordedDate", "serverName", "traceType"],
    );
    table.print();
}

pub fn occurrence(answer: &Value) {
    let exception = &answer["exception"];
    if exception.is_null() {
        return println!("No occurrence returned.");
    }
    labelled(
        exception,
        &[
            ("ID:", "id"),
            ("HASH:", "exceptionHash"),
            ("RECORDED AT:", "recordedDate"),
            ("SERVER:", "serverName"),
            ("APP VERSION:", "appVersion"),
            ("TRACE TYPE:", "traceType"),
        ],
    );
    if_any("TRACE ID:", &exception["traceId"]);
    related(answer, 14);
    let session = [&answer["sessionId"], &exception["sessionId"]];
    if let Some(session) = session.into_iter().find(|id| id.is_string()) {
        if_any("SESSION ID:", session);
    }
    println!("\nSTACK TRACE:\n{}", text(&exception["stackTrace"]));
}

pub fn ai_trace(answer: &Value) {
    let call = &answer["aiTrace"];
    if !call.is_null() {
        ai_call(call);
    }
    if answer.get("conversation").is_some() {
        println!("\nCONVERSATION available (use --output json to view).");
    }
}

fn ai_call(call: &Value) {
    labelled(
        call,
        &[
            ("ID:", "id"),
            ("TRACE:", "traceName"),
            ("RECORDED AT:", "recordedDate"),
            ("MODEL:", "model"),
            ("PROVIDER:", "provider"),
            ("OPERATION:", "operation"),
        ],
    );
    println!(
        "TOKENS:       {} in / {} out / {} total",
        cell(call, "inputTokens"),
        cell(call, "outputTokens"),
        cell(call, "totalTokens")
    );
    let cost = call["totalCost"].as_f64().unwrap_or_default();
    println!("COST:         {cost:.6}");
    println!("DURATION:     {}", cell(call, "duration"));
    if_any("TRACE ID:", &call["traceId"]);
    if_any("CONVERSATION:", &call["conversationId"]);
    let joined = |field: &str| {
        let words = rows(&call[field]).iter().filter_map(Value::as_str);
        words.collect::<Vec<_>>().join(", ")
    };
    if let Some(count @ 1..) = call["toolCallCount"].as_u64() {
        println!("TOOL CALLS:   {count} ({})", joined("toolNames"));
    }
    if call["flagged"] == true {
        println!("FLAGGED:      {}", joined("flaggedTerms"));
    }
}
