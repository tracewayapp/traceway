use super::{Table, cells::time, rows};
use crate::commands::sre::{Command, dollars};
use serde_json::Value;

/// A text that may be missing, as nothing.
fn text(value: &Value) -> String {
    value.as_str().unwrap_or_default().to_owned()
}

fn number(value: &Value) -> i64 {
    value.as_i64().unwrap_or_default()
}

fn money(value: &Value) -> String {
    dollars(number(value))
}

pub fn print(command: &Command, answer: &Value) {
    match command {
        Command::Status => status(answer),
        Command::Reports { .. } => reports(answer),
        Command::Investigate { .. } => println!(
            "Successfully started the Investigation {}. Follow it with 'traceway-write sre reports'.",
            text(&answer["investigationId"])
        ),
        Command::Enable | Command::Disable => {
            println!("{}", text(&answer["message"]));
            if let Some(url) = answer["url"].as_str() {
                println!("{url}");
            }
        }
        Command::Limit { .. } => println!(
            "Successfully updated the Monthly Maximum to {}.",
            money(&answer["monthlyMaxCents"])
        ),
    }
}

fn status(answer: &Value) {
    let state = match answer["state"].as_str() {
        _ if answer["freeOnly"] == true => {
            "on for its free bug fixes; `sre enable` keeps it going after them"
        }
        Some("on") => "on",
        Some("off") => "off (paused)",
        Some("not_enabled") => "not enabled",
        _ => "",
    };
    println!("AI SRE: {state}");
    let resets = match time(&answer["monthResets"], "%b %-d").as_str() {
        "" => String::new(),
        day => format!(", resets {day}"),
    };
    println!(
        "This month: {} of {}{resets}",
        money(&answer["monthSpentCents"]),
        money(&answer["monthlyMaxCents"])
    );
    println!("Free bug fixes left: {}", number(&answer["freeFixesLeft"]));
    println!(
        "Prices: {} per bug fix, {} per Slack answer; failed or canceled work is free",
        money(&answer["bugFixCents"]),
        money(&answer["slackAnswerCents"])
    );
    if let Some(channel) = answer["slackChannel"].as_str() {
        println!("Slack: {channel}");
    }
    let working = rows(&answer["working"]);
    if !working.is_empty() {
        println!("Working on:");
    }
    for run in working {
        println!(
            "  {}: {} in {} (issue {}, started {})",
            text(&run["step"]),
            text(&run["subject"]),
            text(&run["projectName"]),
            text(&run["issue"]),
            time(&run["started"], "%H:%M")
        );
    }
    println!("Projects:");
    for project in rows(&answer["projects"]) {
        let name = text(&project["name"]);
        match project["repository"].as_str() {
            None => println!("  {name}: not watched"),
            Some(repository) if project["pullRequests"] == true => {
                println!("  {name} → {repository} (pull requests)");
            }
            Some(repository) => println!("  {name} → {repository} (GitHub issues)"),
        }
    }
    println!("Manage: {}", text(&answer["pageUrl"]));
}

fn reports(answer: &Value) {
    let mut table = Table::new("STARTED|PROJECT|ISSUE|RESULT|TITLE|LINK");
    for run in rows(&answer["runs"]) {
        let title = match text(&run["title"]) {
            title if title.is_empty() => text(&run["subject"]),
            title => title,
        };
        table.push(vec![
            time(&run["created"], "%Y-%m-%d %H:%M"),
            text(&run["projectName"]),
            text(&run["issue"]),
            outcome(run),
            title,
            text(&run["url"]),
        ]);
    }
    table.print();
    println!(
        "Page {}, {} reports in all",
        number(&answer["page"]),
        number(&answer["total"])
    );
}

fn outcome(run: &Value) -> String {
    match (run["status"].as_str(), run["outcome"].as_str()) {
        (Some("queued" | "running"), _) => match run["step"].as_str() {
            Some(step) => step.to_lowercase(),
            None => "working".into(),
        },
        (Some("failed"), _) => "failed, not charged".into(),
        (Some("canceled"), _) => "canceled".into(),
        (_, Some("pull_request")) => "pull request".into(),
        (_, Some("issue")) => "GitHub issue".into(),
        _ => "done".into(),
    }
}
