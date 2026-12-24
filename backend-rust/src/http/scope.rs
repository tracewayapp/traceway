//! What belongs to the request being answered, reachable from the blocking thread that answers it.

use std::{
    cell::RefCell,
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, Ordering},
    },
};

use crate::{
    error::{Result, internal},
    monitoring,
    unwind::Lock,
};

#[derive(Clone, Default)]
pub struct Scope(Arc<Inner>);

#[derive(Default)]
struct Inner {
    abandoned: AtomicBool,
    failure: Mutex<Option<String>>,
}

tokio::task_local! {
    static TASK: Scope;
}
thread_local! {
    static THREAD: RefCell<Option<Scope>> = const { RefCell::new(None) };
}

impl Scope {
    pub fn current() -> Option<Self> {
        TASK.try_with(Self::clone)
            .ok()
            .or_else(|| THREAD.with_borrow(Clone::clone))
    }

    /// Whether the client hung up, so that nobody waits for the rest of the answer.
    pub fn abandoned(&self) -> bool {
        self.0.abandoned.load(Ordering::Relaxed)
    }

    /// Remembers what went wrong inside, for the server's own log.
    pub fn fail(&self, message: String) {
        *self.0.failure.guard() = Some(message);
    }

    pub fn failure(&self) -> Option<String> {
        self.0.failure.guard().take()
    }

    /// Answers a request within this scope. Hyper drops the future of a client that hangs up, which
    /// marks the scope as abandoned.
    pub async fn run<F: Future>(self, answer: F) -> F::Output {
        let unfinished = Unfinished(Some(self.clone()));
        let answer = TASK.scope(self, answer).await;
        unfinished.done();
        answer
    }

    fn enter<T>(scope: Option<Self>, work: impl FnOnce() -> T) -> T {
        struct Restore(Option<Scope>);
        impl Drop for Restore {
            fn drop(&mut self) {
                THREAD.replace(self.0.take());
            }
        }
        let _restore = Restore(THREAD.replace(scope));
        work()
    }
}

struct Unfinished(Option<Scope>);

impl Unfinished {
    fn done(mut self) {
        self.0 = None;
    }
}

impl Drop for Unfinished {
    fn drop(&mut self) {
        if let Some(scope) = &self.0 {
            scope.0.abandoned.store(true, Ordering::Relaxed);
        }
    }
}

/// Whether the client of the request this thread works on hung up.
pub fn abandoned() -> bool {
    Scope::current().is_some_and(|scope| scope.abandoned())
}

/// Runs `work` on the blocking pool, within the caller's span and request. A panic, which the panic
/// hook has already reported, goes on in the caller.
pub async fn blocking<T: Send + 'static>(work: impl FnOnce() -> T + Send + 'static) -> Result<T> {
    let scope = Scope::current();
    match monitoring::blocking(move || Scope::enter(scope, work)).await {
        Ok(value) => Ok(value),
        Err(error) => match error.try_into_panic() {
            Ok(payload) => std::panic::resume_unwind(payload),
            Err(error) => Err(internal(error)),
        },
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Duration;

    #[tokio::test]
    async fn a_blocking_thread_learns_that_its_client_hung_up() {
        let (send, receive) = std::sync::mpsc::channel();
        let request = Scope::default().run(blocking(move || {
            for _ in 0..500 {
                if abandoned() {
                    break;
                }
                std::thread::sleep(Duration::from_millis(2));
            }
            send.send(abandoned()).unwrap();
        }));
        let hung_up = tokio::time::timeout(Duration::from_millis(20), request).await;
        assert!(hung_up.is_err());
        let noticed = tokio::task::spawn_blocking(move || receive.recv().unwrap());
        assert!(noticed.await.unwrap());
    }

    #[tokio::test]
    async fn an_answered_request_is_not_abandoned() {
        let scope = Scope::default();
        scope.clone().run(async {}).await;
        assert!(!scope.abandoned());
    }
}
