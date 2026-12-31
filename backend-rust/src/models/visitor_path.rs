//! The routes that sessions move through, and the log records that tell of them.

use serde::Serialize;

/// The attribute that names an event.
pub const EVENT: &str = "event.name";

/// An event of a session.
pub struct Record {
    pub session: String,
    pub event: String,
    pub route: String,
    /// It precedes the period, which only tells that its session began before it.
    pub early: bool,
    pub attributes: String,
}

#[derive(Debug, Default, PartialEq, Serialize)]
pub struct Graph {
    pub sessions: usize,
    pub nodes: Vec<Node>,
    pub links: Vec<Link>,
    pub suggestions: Vec<String>,
}

#[derive(Debug, PartialEq, Serialize)]
pub struct Node {
    /// From 1.
    pub step: usize,
    #[serde(flatten)]
    pub kind: Kind,
    pub sessions: usize,
}

#[derive(Debug, PartialEq, Serialize)]
#[serde(tag = "kind", rename_all = "lowercase")]
pub enum Kind {
    Route {
        route: String,
    },
    /// All routes of the step that are not among the most visited.
    Other,
    Exit,
}

/// How many sessions went from one node to another, which it names by their place in the list.
#[derive(Debug, PartialEq, Serialize)]
pub struct Link {
    pub source: usize,
    pub target: usize,
    pub sessions: usize,
}
