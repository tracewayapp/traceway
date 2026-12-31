//! AI SRE, Traceway Cloud's agent that investigates new errors and opens tested fixes in GitHub:
//! the `sre` commands of the write edition and the MCP tools of a Cloud instance.
use super::{Context, Project};
use crate::{
    answers::{complete, rows},
    api::{Api, Body, Method, Query, segment},
    edition::Edition,
    error::{Failure, Kind, Result, usage},
    profiles::{Files, State},
};
use serde_json::{Value, json};
use std::{env, ops::RangeInclusive};
use url::Url;
use uuid::Uuid;

const HOST: &str = "cloud.tracewayapp.com";
const PAGE_SIZES: RangeInclusive<i64> = 1..=100;
const DOLLARS: RangeInclusive<f64> = 0. ..=100_000.;

/// `TRACEWAY_CLOUD_ORIGIN` names one more origin to treat as Cloud, for running a Cloud build locally.
pub fn is_cloud(instance: &str) -> bool {
    let Ok(url) = Url::parse(instance.trim()) else {
        return false;
    };
    let extra = env::var("TRACEWAY_CLOUD_ORIGIN").unwrap_or_default();
    let extra = Url::parse(extra.trim());
    url.host_str() == Some(HOST)
        || extra.is_ok_and(|extra| extra.has_host() && extra.origin() == url.origin())
}

/// Whether the current profile is one of Traceway Cloud, so that `--help` lists the commands.
pub fn is_offered(edition: Edition) -> bool {
    let Ok(files) = Files::of(edition) else {
        return false;
    };
    let (Ok(config), Ok(state)) = (files.config(), files.state()) else {
        return false;
    };
    let profile = config.profiles.get(&State::choose(&state, None));
    profile.is_some_and(|profile| is_cloud(&profile.url))
}

/// The AI SRE of the organization that a project belongs to.
struct Sre<'a, A> {
    project: &'a mut Project<A>,
    organization: i64,
}

impl<'a, A: Api> Sre<'a, A> {
    fn of(project: &'a mut Project<A>) -> Result<Self> {
        let projects = project.api.get("projects", &[])?;
        let mut projects = projects.as_array().into_iter().flatten();
        let own = projects.find(|row| row["id"] == *project.id);
        let organization = own.and_then(|row| row["organizationId"].as_i64());
        let organization = organization
            .filter(|id| *id != 0)
            .ok_or_else(|| Failure::new(Kind::NotFound, "resource not found").without_hint())?;
        Ok(Self {
            project,
            organization,
        })
    }

    fn path(&self, path: &str) -> String {
        format!("organizations/{}/sre{path}", self.organization)
    }

    fn get(&mut self, path: &str, query: Query) -> Result {
        let answer = self.project.api.get(&self.path(path), query);
        answer.map_err(unavailable)
    }

    /// The writes name a project of the organization for Agent Access.
    fn send(&mut self, method: Method, path: &str, body: Value) -> Result {
        let path = self.path(path);
        let answer = self.project.send(method, &path, &[], Body::Json(body));
        answer.map_err(unavailable)
    }

    fn status(&mut self) -> Result {
        let mut status = self.get("/status", &[])?;
        let defaults = json!({
            "organizationId": 0, "on": false, "state": "", "freeFixesLeft": 0,
            "monthSpentCents": 0, "monthlyMaxCents": 0, "bugFixCents": 0, "slackAnswerCents": 0,
            "projects": null, "working": null, "pageUrl": "",
        });
        complete(&mut status, &defaults);
        let defaults = json!({"projectId": "", "name": "", "pullRequests": false});
        rows(&mut status, "projects").for_each(|row| complete(row, &defaults));
        Ok(status)
    }

    fn reports(&mut self, page: i64, size: i64) -> Result {
        let (page, size) = (page.to_string(), size.to_string());
        let mut reports = self.get("/runs", &[("page", &page), ("pageSize", &size)])?;
        let defaults = json!({"runs": null, "total": 0, "page": 0, "pageSize": 0});
        complete(&mut reports, &defaults);
        Ok(reports)
    }

    /// Returns the id of the investigation.
    fn investigate(&mut self, hash: &str) -> Result<Value> {
        let path = format!("/projects/{}/investigate", segment(&self.project.id));
        let body = json!({"issue": hash, "requestID": Uuid::new_v4().to_string()});
        let mut run = self.send(Method::POST, &path, body)?;
        Ok(run["id"].take())
    }

    fn switch(&mut self, on: bool) -> Result {
        let mut result = self.send(Method::POST, "/switch", json!({"enabled": on}))?;
        complete(&mut result, &json!({"on": false, "message": ""}));
        Ok(result)
    }

    /// Returns the maximum in cents as stored: Cloud rounds it down to what it bills in.
    fn limit(&mut self, dollars: f64) -> Result<i64> {
        let body = json!({"monthlyMaxCents": cents(dollars)});
        let stored = self.send(Method::PUT, "", body)?;
        Ok(stored["monthlyMaxCents"].as_i64().unwrap_or_default())
    }
}

/// Every AI SRE server answers these routes, so a 404 means that this one runs no AI SRE.
fn unavailable(failure: Failure) -> Failure {
    match failure.kind {
        Kind::NotFound => not_available("AI SRE is not available on this server"),
        _ => failure,
    }
}

fn not_available(message: impl Into<String>) -> Failure {
    Failure::new(Kind::NotAvailable, message).without_hint()
}

/// Rounds down, since a maximum is never raised. The margin keeps 0.29 from being 28.999… cents.
fn cents(dollars: f64) -> i64 {
    (dollars * 100. + 1e-6).floor() as i64
}

pub fn dollars(cents: i64) -> String {
    format!("${:.2}", cents as f64 / 100.)
}

fn is_hash(text: &str) -> bool {
    text.len() == 16 && text.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
}

/// One of the MCP tools, with its arguments checked.
pub enum Tool<'a> {
    Status,
    Reports { page: i64, size: i64 },
    Investigate(&'a str),
    Switch(bool),
    Limit(f64),
}

impl<'a> Tool<'a> {
    pub fn read(name: &str, arguments: &'a Value) -> Result<Option<Self>> {
        let number = |key: &str, default| match arguments[key].as_i64() {
            None | Some(0) => default,
            Some(n) => n,
        };
        Ok(Some(match name {
            "get_ai_sre" => Self::Status,
            "list_ai_sre_reports" => {
                let (page, size) = (number("page", 1), number("page_size", 20));
                if page < 1 {
                    return Err(usage("page must be 1 or greater"));
                }
                if !PAGE_SIZES.contains(&size) {
                    return Err(usage("page_size must be between 1 and 100"));
                }
                Self::Reports { page, size }
            }
            "investigate_issue" => {
                let hash = arguments["hash"].as_str().unwrap_or_default();
                if !is_hash(hash) {
                    return Err(usage(
                        "hash must be an exception group hash: 16 lowercase hex characters",
                    ));
                }
                Self::Investigate(hash)
            }
            "set_ai_sre_enabled" => Self::Switch(arguments["enabled"] == true),
            "set_ai_sre_monthly_limit" => {
                let dollars = arguments["dollars"].as_f64().unwrap_or_default();
                if !DOLLARS.contains(&dollars) {
                    return Err(usage("dollars must be between 0 and 100000"));
                }
                Self::Limit(dollars)
            }
            _ => return Ok(None),
        }))
    }

    pub fn run<A: Api>(self, project: &mut Project<A>) -> Result {
        let mut sre = Sre::of(project)?;
        match self {
            Self::Status => sre.status(),
            Self::Reports { page, size } => sre.reports(page, size),
            Self::Investigate(hash) => Ok(json!({
                "status": "started",
                "investigationId": sre.investigate(hash)?,
                "message": "Successfully started the Investigation. Its pull request or GitHub issue appears in the AI SRE reports in a few minutes.",
            })),
            Self::Switch(on) => sre.switch(on),
            Self::Limit(amount) => {
                let cents = sre.limit(amount)?;
                let message = format!(
                    "Successfully updated the Monthly Maximum to {}",
                    dollars(cents)
                );
                Ok(json!({"monthlyMaxCents": cents, "message": message}))
            }
        }
    }
}

#[derive(clap::Subcommand)]
pub enum Command {
    /// Whether AI SRE is on, this month's spend, free bug fixes left, and the repository of each project
    Status,
    /// AI SRE investigations in the organization, newest first
    Reports {
        /// Page number
        #[arg(long, default_value_t = 1, allow_negative_numbers = true)]
        page: i64,
        /// Reports per page (1 to 100)
        #[arg(long, default_value_t = 20, allow_negative_numbers = true)]
        page_size: i64,
    },
    /// Ask AI SRE to investigate an issue of the current project (billed after the free bug fixes)
    Investigate {
        /// Issue hash, 16 hex characters, from "exceptions list"
        hash: String,
    },
    /// Turn AI SRE on for the organization (subscribes the add-on with the card on file)
    Enable,
    /// Turn AI SRE off for the organization (pauses it; billing stays set up)
    Disable,
    /// Set the most AI SRE may bill the organization in a month, in US dollars
    Limit {
        /// Dollar amount from 0 to 100000, e.g. 50
        dollars: String,
    },
}

fn read_hash(text: &str) -> Result<String> {
    let hash = text.trim().to_lowercase();
    if !is_hash(&hash) {
        return Err(
            usage("the issue hash is 16 hex characters, as 'exceptions list' shows it")
                .hint("traceway-write exceptions list"),
        );
    }
    Ok(hash)
}

fn read_amount(text: &str) -> Result<f64> {
    let amount = text.strip_prefix('$').unwrap_or(text).parse().ok();
    amount
        .filter(|amount| DOLLARS.contains(amount))
        .ok_or_else(|| {
            usage("the monthly maximum is a dollar amount from 0 to 100000")
                .hint("traceway-write sre limit 50")
        })
}

impl Command {
    pub fn run(&self, context: &Context) -> Result {
        match self {
            Self::Status => Sre::of(&mut cloud(context)?)?.status(),
            Self::Reports { page, page_size } => {
                if *page < 1 || !PAGE_SIZES.contains(page_size) {
                    return Err(usage("--page must be 1 or more and --page-size 1 to 100")
                        .hint("traceway-write sre reports --page 1 --page-size 20"));
                }
                Sre::of(&mut cloud(context)?)?.reports(*page, *page_size)
            }
            Self::Investigate { hash } => {
                let hash = read_hash(hash)?;
                let mut project = cloud(context)?;
                let mut sre = Sre::of(&mut project)?;
                context.confirm(&[
                    format!(
                        "About to ask AI SRE to investigate issue {hash} in project {}.",
                        sre.project.id
                    ),
                    "It is billed after the organization's free bug fixes; failed investigations are free.".into(),
                ])?;
                Ok(json!({
                    "status": "started",
                    "investigationId": sre.investigate(&hash)?,
                    "issue": hash,
                    "message": "Successfully started the Investigation",
                }))
            }
            Self::Enable => switch(
                context,
                true,
                "The first bug fixes are free, then each is billed through Stripe.",
            ),
            Self::Disable => switch(
                context,
                false,
                "It stops investigating errors and answering in Slack.",
            ),
            Self::Limit { dollars } => {
                let amount = read_amount(dollars)?;
                let mut project = cloud(context)?;
                let mut sre = Sre::of(&mut project)?;
                context.confirm(&[format!(
                    "About to set AI SRE's monthly maximum to ${amount:.2} for organization {}.",
                    sre.organization
                )])?;
                Ok(json!({
                    "monthlyMaxCents": sre.limit(amount)?,
                    "message": "Successfully updated the Monthly Maximum",
                }))
            }
        }
    }
}

fn switch(context: &Context, on: bool, effect: &str) -> Result {
    let mut project = cloud(context)?;
    let mut sre = Sre::of(&mut project)?;
    let state = if on { "on" } else { "off" };
    context.confirm(&[format!(
        "About to turn AI SRE {state} for organization {}. {effect}",
        sre.organization
    )])?;
    sre.switch(on)
}

/// The project, if it is one of Traceway Cloud.
fn cloud(context: &Context) -> Result<Project<crate::session::Session>> {
    let project = context.project()?;
    let url = project.api.url();
    if !is_cloud(url) {
        let message =
            format!("AI SRE is part of Traceway Cloud ({HOST}), and this profile is {url}");
        return Err(
            not_available(message).hint(format!("traceway-write login --url https://{HOST}"))
        );
    }
    Ok(project)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reads_amounts() {
        assert_eq!(read_amount("$12.39").map(cents).ok(), Some(1239));
        assert_eq!(read_amount("0.29").map(cents).ok(), Some(29));
        for text in [
            "",
            "$",
            "$$5",
            "abc",
            "NaN",
            "inf",
            "-1",
            "100000.01",
            " 5",
            "1_0",
        ] {
            assert!(read_amount(text).is_err(), "{text}");
        }
    }

    #[test]
    fn reads_hashes() {
        assert_eq!(read_hash(" 1B74E1356D9E56AB ").unwrap(), "1b74e1356d9e56ab");
        assert!(read_hash("1b74e1356d9e56aß").is_err());
    }
}
