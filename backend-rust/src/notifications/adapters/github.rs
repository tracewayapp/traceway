use reqwest::blocking::{Client, RequestBuilder};
use serde::Deserialize;
use serde_json::json;
use url::Url;

use super::{Answer, Failure, required};
use crate::{json::or_default, notifications::message::Message};

const MAX_TITLE: usize = 256;
const MAX_BODY: usize = 65536;

/// Opens an issue for every alert.
#[derive(Clone, Debug, Default, Deserialize)]
#[serde(default)]
pub struct GitHub {
    pub token: String,
    pub owner: String,
    pub repo: String,
    #[serde(deserialize_with = "or_default")]
    pub labels: Vec<String>,
}

impl GitHub {
    pub fn validate(&self) -> Result<(), String> {
        required(&self.token, "GitHub token is required")?;
        required(&self.owner, "GitHub owner is required")?;
        required(&self.repo, "GitHub repo is required")
    }

    pub fn request(&self, client: &Client, message: &Message) -> anyhow::Result<RequestBuilder> {
        let mut url = Url::parse("https://api.github.com/repos")?;
        if let Ok(mut path) = url.path_segments_mut() {
            path.extend([&self.owner, &self.repo, "issues"]);
        }
        let mut body = message.body.clone();
        if let Some(url) = message.absolute_url().filter(|url| !body.contains(*url)) {
            body += &format!("\n\n[View in Traceway]({url})");
        }
        let mut issue = json!({
            "title": message.subject.chars().take(MAX_TITLE).collect::<String>(),
            "body": body.chars().take(MAX_BODY).collect::<String>(),
        });
        if !self.labels.is_empty() {
            issue["labels"] = json!(self.labels);
        }
        Ok(client
            .post(url)
            .bearer_auth(&self.token)
            .header("Accept", "application/vnd.github+json")
            .json(&issue))
    }

    pub(super) fn accept(answer: &Answer) -> Result<(), Failure> {
        match answer.status {
            201 => Ok(()),
            _ => Err(answer.refused("GitHub", &[400, 401, 404, 410, 422])),
        }
    }
}
