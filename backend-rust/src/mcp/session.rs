//! The sessions of MCP clients. They live in memory: a client whose session is gone starts another.

use std::{
    collections::HashMap,
    sync::Mutex,
    time::{Duration, Instant},
};

use axum::http::StatusCode;
use tokio::sync::watch;
use uuid::Uuid;

use super::Refusal;
use crate::unwind::Lock;

/// How long a session outlives its client's last request. Most clients never close theirs.
const IDLE: Duration = Duration::from_secs(3600);

#[derive(Default)]
pub struct Sessions(Mutex<HashMap<String, Session>>);

struct Session {
    user: i64,
    write: bool,
    /// Requests being answered.
    busy: usize,
    last: Instant,
    /// Dropped with the session, which ends its stream.
    open: watch::Sender<()>,
}

impl Session {
    fn is_live(&self) -> bool {
        self.busy > 0 || self.last.elapsed() < IDLE
    }
}

/// Lets a stream wait for the end of its session.
pub struct Closed(watch::Receiver<()>);

impl Closed {
    pub async fn wait(mut self) {
        while self.0.changed().await.is_ok() {}
    }
}

/// Keeps a session alive while one of its requests is answered.
pub struct Busy<'s> {
    sessions: &'s Sessions,
    id: String,
}

impl Drop for Busy<'_> {
    fn drop(&mut self) {
        if let Some(session) = self.sessions.0.guard().get_mut(&self.id) {
            session.busy -= 1;
            session.last = Instant::now();
        }
    }
}

fn not_found() -> Refusal {
    Refusal::Transport(StatusCode::NOT_FOUND, "session not found".into())
}

impl Sessions {
    pub fn open(&self, user: i64, write: bool) -> String {
        let id = Uuid::new_v4().simple().to_string();
        let session = Session {
            user,
            write,
            busy: 0,
            last: Instant::now(),
            open: watch::Sender::new(()),
        };
        self.0.guard().insert(id.clone(), session);
        id
    }

    pub(super) fn check(&self, id: &str, user: i64, write: bool) -> Result<(), Refusal> {
        let sessions = self.0.guard();
        let session = sessions
            .get(id)
            .filter(|session| session.write == write && session.is_live())
            .ok_or_else(not_found)?;
        if session.user != user {
            let reason = "session user mismatch";
            return Err(Refusal::Transport(StatusCode::FORBIDDEN, reason.into()));
        }
        Ok(())
    }

    pub fn busy(&self, id: &str) -> Busy<'_> {
        if let Some(session) = self.0.guard().get_mut(id) {
            session.busy += 1;
        }
        Busy {
            sessions: self,
            id: id.to_owned(),
        }
    }

    /// Takes the one stream a session has.
    pub(super) fn listen(&self, id: &str) -> Result<Closed, Refusal> {
        let sessions = self.0.guard();
        let session = sessions.get(id).ok_or_else(not_found)?;
        if session.open.receiver_count() > 0 {
            let reason = "this session has a stream already";
            return Err(Refusal::Transport(StatusCode::CONFLICT, reason.into()));
        }
        Ok(Closed(session.open.subscribe()))
    }

    pub fn close(&self, id: &str) {
        self.0.guard().remove(id);
    }

    pub fn prune(&self) {
        self.0.guard().retain(|_, session| session.is_live());
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn belongs_to_a_user_and_a_mount() {
        let sessions = Sessions::default();
        let id = sessions.open(1, false);
        assert!(sessions.check(&id, 1, false).is_ok());
        assert!(sessions.check(&id, 2, false).is_err());
        assert!(sessions.check(&id, 1, true).is_err());
        sessions.close(&id);
        assert!(sessions.check(&id, 1, false).is_err());
    }

    #[tokio::test]
    async fn has_one_stream_until_it_closes() {
        let sessions = Sessions::default();
        let id = sessions.open(1, false);
        let Ok(stream) = sessions.listen(&id) else {
            panic!("no stream");
        };
        assert!(sessions.listen(&id).is_err());
        sessions.close(&id);
        stream.wait().await;
    }

    #[test]
    fn outlives_a_long_answer() {
        let sessions = Sessions::default();
        let id = sessions.open(1, false);
        let long_ago = Instant::now().checked_sub(IDLE * 2);
        let busy = sessions.busy(&id);
        sessions.0.guard().get_mut(&id).unwrap().last = long_ago.unwrap();
        sessions.prune();
        assert!(sessions.check(&id, 1, false).is_ok());
        drop(busy);
        sessions.0.guard().get_mut(&id).unwrap().last = long_ago.unwrap();
        sessions.prune();
        assert!(sessions.check(&id, 1, false).is_err());
    }
}
