//! Conversations: the calls that share an id, each of them a turn.

use std::{collections::BTreeSet, sync::Arc};

use axum::{Json, extract::State};
use chrono::{DateTime, Utc};
use serde::{Deserialize, Serialize};

use super::{Payload, payload};
use crate::{
    app::App,
    error::{Result, err},
    middleware::extract::Body,
    models::{
        ai_trace::{Call, Conversation, ConversationSearch, Facets, Thresholds},
        page::Pagination,
        project::Project,
    },
    monitoring,
    repositories::telemetry::{ai_conversations, ai_traces},
};

/// Turns of a conversation that come with what was said.
const MAX_PAYLOADS: usize = 200;

#[derive(Serialize)]
pub(super) struct Conversations {
    data: Vec<Conversation>,
    pagination: Pagination,
    thresholds: Thresholds,
    facets: Facets,
}

pub(super) fn grouped(
    State(app): State<Arc<App>>,
    project: Project,
    Body(search): Body<ConversationSearch>,
) -> Result<Json<Conversations>> {
    let page = search.base.pagination.check()?;
    let _loading = monitoring::span("loading ai conversations");
    let db = app.view(None)?;
    let facets = ai_conversations::facets(&db, &project.id, &search.base)?;
    let (data, count, thresholds) = ai_conversations::list(&db, &project.id, &search)?;
    Ok(Json(Conversations {
        data,
        pagination: page.of(count),
        thresholds,
        facets,
    }))
}

/// One conversation. Without a bound, that side of the range is open.
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Lookup {
    #[serde(default)]
    conversation_id: String,
    from_date: Option<DateTime<Utc>>,
    to_date: Option<DateTime<Utc>>,
}

#[derive(Serialize)]
pub(super) struct Turns {
    data: Vec<Turn>,
    stats: Stats,
}

#[derive(Serialize)]
struct Turn {
    #[serde(flatten)]
    call: Call,
    #[serde(flatten)]
    payload: Payload,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Stats {
    turns: usize,
    total_tokens: i64,
    total_cost: f64,
    tool_call_count: i64,
    /// In milliseconds.
    avg_duration: f64,
    models: BTreeSet<String>,
    flagged: bool,
    flagged_terms: BTreeSet<String>,
    user_id: String,
    first_seen: Option<DateTime<Utc>>,
    last_seen: Option<DateTime<Utc>>,
}

impl Stats {
    fn of(calls: &[Call]) -> Self {
        let duration: f64 = calls.iter().map(|call| call.duration as f64).sum();
        let user = calls.iter().rfind(|call| !call.user_id.is_empty());
        let models = calls.iter().map(|call| call.model.clone());
        Self {
            turns: calls.len(),
            total_tokens: calls.iter().map(|call| call.total_tokens).sum(),
            total_cost: calls.iter().map(|call| call.total_cost).sum(),
            tool_call_count: calls.iter().map(|call| call.tool_call_count).sum(),
            avg_duration: duration / calls.len().max(1) as f64 / 1e6,
            models: models.filter(|model| !model.is_empty()).collect(),
            flagged: calls.iter().any(|call| call.flagged),
            flagged_terms: calls
                .iter()
                .flat_map(|call| call.flagged_terms.iter().cloned())
                .collect(),
            user_id: user.map(|call| call.user_id.clone()).unwrap_or_default(),
            first_seen: calls.first().map(|call| call.recorded_at),
            last_seen: calls.last().map(|call| call.recorded_at),
        }
    }
}

pub(super) fn read(
    State(app): State<Arc<App>>,
    project: Project,
    Body(lookup): Body<Lookup>,
) -> Result<Json<Turns>> {
    if lookup.conversation_id.is_empty() {
        return Err(err(400, "conversationId is required"));
    }
    let _loading = monitoring::span("loading ai conversation");
    let calls = ai_traces::of_conversation(
        &*app.view(None)?,
        &project.id,
        &lookup.conversation_id,
        lookup.from_date,
        lookup.to_date,
    )?;
    if calls.is_empty() {
        return Err(err(404, "Conversation not found"));
    }
    let stats = Stats::of(&calls);
    let turn = |(index, call): (usize, Call)| {
        let payload = if index < MAX_PAYLOADS {
            payload(&call).unwrap_or_default()
        } else {
            Payload::default()
        };
        Turn { call, payload }
    };
    let data = calls.into_iter().enumerate().map(turn).collect();
    Ok(Json(Turns { data, stats }))
}
