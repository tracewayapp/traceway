//! Spans that are still open, and which of them is the current one.
//!
//! The current span is the innermost one entered on this thread, else the one of the task Tokio is
//! polling ([`scoped`]). Everything recorded without naming a span goes to it.

use std::{
    cell::RefCell,
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, AtomicUsize, Ordering},
    },
};

use opentelemetry_proto::tonic::{
    common::v1::KeyValue,
    trace::v1::{Span, Status, span::Event, span::SpanKind, status::StatusCode},
};
use tokio::task::JoinHandle;

use super::{
    exception::{self, Exception},
    export::{self, deliver, enabled},
    sql,
    wire::{boolean, double, int, now, span_id, string, trace_id},
};
use crate::unwind::Lock;

/// How many spans of a task wait for it to turn out not to be idle.
const HELD_SPANS: usize = 64;
/// W3C: sampled, and whether the parent is known to be remote or not.
const SAMPLED: u32 = 0x101;
const REMOTE_PARENT: u32 = 0x200;

/// What a span without a local parent is the span of.
#[derive(Clone, Copy, PartialEq)]
pub enum Root {
    Request,
    Task,
}

/// The spans of a task, held back until it ends or there are many: an idle one is not reported.
#[derive(Default)]
pub struct Hold {
    spans: Vec<Span>,
    released: bool,
}

struct Active {
    trace: [u8; 16],
    id: [u8; 8],
    /// None once it has ended.
    span: Mutex<Option<Span>>,
    root: Option<Root>,
    /// The request or task it belongs to, when that is another span.
    within: Option<Ctx>,
    /// Whether the statements under it get spans of their own.
    statements: bool,
    hold: Option<Arc<Mutex<Hold>>>,
    idle: AtomicBool,
    panicked: AtomicBool,
    /// Internal errors made under it, the last of which ended it if one did.
    errors: Mutex<Vec<Exception>>,
}

/// A span that is still open: a request, a task or a step of one.
#[derive(Clone)]
pub struct Ctx(Arc<Active>);

thread_local! {
    static ENTERED: RefCell<Vec<Ctx>> = const { RefCell::new(Vec::new()) };
}
tokio::task_local! {
    static POLLED: Ctx;
}

pub fn current() -> Option<Ctx> {
    ENTERED
        .with(|entered| entered.borrow().last().cloned())
        .or_else(|| POLLED.try_with(Ctx::clone).ok())
}

/// Makes a span the current one of this thread until it is dropped.
pub struct Entered(());

pub fn enter(ctx: Ctx) -> Entered {
    ENTERED.with(|entered| entered.borrow_mut().push(ctx));
    Entered(())
}

impl Drop for Entered {
    fn drop(&mut self) {
        sql::end_batches();
        ENTERED.with(|entered| entered.borrow_mut().pop());
    }
}

/// Runs `f` with `ctx` as the current span of this thread.
pub fn within<T>(ctx: Option<Ctx>, f: impl FnOnce() -> T) -> T {
    let _entered = ctx.map(enter);
    f()
}

/// Runs a future with `ctx` as its current span, wherever it is polled.
pub async fn scoped<F: Future>(ctx: Option<Ctx>, f: F) -> F::Output {
    match ctx {
        Some(ctx) => POLLED.scope(ctx, f).await,
        None => f.await,
    }
}

/// How many calls of [`blocking`] have not returned.
pub static BLOCKING: AtomicUsize = AtomicUsize::new(0);

/// `spawn_blocking` that keeps the caller's current span.
pub fn blocking<T: Send + 'static>(f: impl FnOnce() -> T + Send + 'static) -> JoinHandle<T> {
    struct Running;
    impl Drop for Running {
        fn drop(&mut self) {
            BLOCKING.fetch_sub(1, Ordering::Relaxed);
        }
    }
    let ctx = current();
    BLOCKING.fetch_add(1, Ordering::Relaxed);
    let running = Running;
    tokio::task::spawn_blocking(move || {
        let _running = running;
        within(ctx, f)
    })
}

impl Ctx {
    fn new(active: Active, span: Span) -> Self {
        *active.span.guard() = Some(Span {
            trace_id: active.trace.into(),
            span_id: active.id.into(),
            start_time_unix_nano: now(),
            ..span
        });
        Self(Arc::new(active))
    }

    /// The span of a request or a task, in the trace of the caller when it names one.
    pub fn root(
        root: Root,
        name: &str,
        attributes: Vec<KeyValue>,
        caller: Option<([u8; 16], [u8; 8])>,
        statements: bool,
    ) -> Self {
        Self::new(
            Active {
                trace: caller.map_or_else(trace_id, |(trace, _)| trace),
                id: span_id(),
                span: Mutex::default(),
                root: Some(root),
                within: None,
                statements,
                hold: (root == Root::Task).then(Arc::default),
                idle: AtomicBool::new(false),
                panicked: AtomicBool::new(false),
                errors: Mutex::default(),
            },
            Span {
                parent_span_id: caller.map(|(_, span)| span.into()).unwrap_or_default(),
                flags: SAMPLED | caller.map_or(0, |_| REMOTE_PARENT),
                name: name.into(),
                kind: match root {
                    Root::Request => SpanKind::Server.into(),
                    Root::Task => SpanKind::Consumer.into(),
                },
                attributes,
                ..Default::default()
            },
        )
    }

    /// A span under `parent`, or the only one of its trace.
    fn child(parent: Option<&Self>, name: &str, kind: SpanKind) -> Self {
        let above = parent.map(|parent| &parent.0);
        Self::new(
            Active {
                trace: above.map_or_else(trace_id, |above| above.trace),
                id: span_id(),
                span: Mutex::default(),
                root: None,
                within: parent.map(|parent| parent.outermost().clone()),
                statements: above.is_none_or(|above| above.statements),
                hold: above.and_then(|above| above.hold.clone()),
                idle: AtomicBool::new(false),
                panicked: AtomicBool::new(false),
                errors: Mutex::default(),
            },
            Span {
                parent_span_id: above.map(|above| above.id.into()).unwrap_or_default(),
                flags: SAMPLED,
                name: name.into(),
                kind: kind.into(),
                ..Default::default()
            },
        )
    }

    /// The request or task it belongs to, else itself.
    fn outermost(&self) -> &Self {
        self.0.within.as_ref().unwrap_or(self)
    }

    fn of_request(&self) -> bool {
        self.outermost().0.root == Some(Root::Request)
    }

    pub fn statements(&self) -> bool {
        self.0.statements
    }

    pub fn ids(&self) -> ([u8; 16], [u8; 8]) {
        (self.0.trace, self.0.id)
    }

    /// Changes the span, unless it has ended.
    pub fn update(&self, change: impl FnOnce(&mut Span)) {
        if let Some(span) = self.0.span.guard().as_mut() {
            change(span);
        }
    }

    /// An attribute set again gets the new value.
    pub fn set(&self, attribute: KeyValue) {
        self.update(|span| {
            let mut attributes = span.attributes.iter_mut();
            match attributes.find(|other| other.key == attribute.key) {
                Some(existing) => *existing = attribute,
                None => span.attributes.push(attribute),
            }
        });
    }

    pub fn fail(&self, exception: &Exception) {
        self.update(|span| {
            span.events.push(Event {
                time_unix_nano: now(),
                name: "exception".into(),
                attributes: exception.attributes(),
                ..Default::default()
            });
            span.status = Some(failure(&exception.message));
        });
    }

    /// Notes an internal error, which is only reported if it ends the request or task.
    pub fn note(&self, exception: Exception) {
        self.outermost().0.errors.guard().push(exception);
    }

    pub fn last_error(&self) -> Option<Exception> {
        self.0.errors.guard().pop()
    }

    /// Reports a panic, and whether a request ran into it.
    pub fn panicked(&self, exception: &Exception) -> bool {
        self.0.panicked.store(true, Ordering::Relaxed);
        self.fail(exception);
        self.of_request()
    }

    pub fn has_panicked(&self) -> bool {
        self.0.panicked.load(Ordering::Relaxed)
    }

    /// A task that found nothing to do is dropped with its spans, unless it failed.
    pub fn idle(&self) {
        self.0.idle.store(true, Ordering::Relaxed);
    }

    pub fn end(&self) {
        self.end_at(now());
    }

    pub fn end_at(&self, end: u64) {
        let Some(mut span) = self.0.span.guard().take() else {
            return;
        };
        span.end_time_unix_nano = end;
        match self.0.root {
            None => send(self.0.hold.as_ref(), span),
            Some(Root::Request) => deliver(export::Event::Span(span)),
            Some(Root::Task) => self.end_task(span),
        }
    }

    fn end_task(&self, mut span: Span) {
        let hold = self
            .0
            .hold
            .as_ref()
            .map(|hold| std::mem::take(&mut *hold.guard()))
            .unwrap_or_default();
        if self.0.idle.load(Ordering::Relaxed) {
            let failed = span
                .status
                .as_ref()
                .is_some_and(|status| status.code() == StatusCode::Error);
            if !hold.released && !failed {
                return;
            }
            span.attributes.push(boolean("traceway.task.idle", true));
        }
        for span in hold.spans.into_iter().chain([span]) {
            deliver(export::Event::Span(span));
        }
    }
}

pub fn failure(message: &str) -> Status {
    Status {
        code: StatusCode::Error.into(),
        message: message.into(),
    }
}

fn send(hold: Option<&Arc<Mutex<Hold>>>, span: Span) {
    let Some(mut hold) = hold.map(|hold| hold.guard()).filter(|hold| !hold.released) else {
        return deliver(export::Event::Span(span));
    };
    hold.spans.push(span);
    if hold.spans.len() >= HELD_SPANS {
        hold.released = true;
        for span in std::mem::take(&mut hold.spans) {
            deliver(export::Event::Span(span));
        }
    }
}

/// Records a step under `parent` that has already ended, such as a statement.
pub fn finished(
    parent: &Ctx,
    name: &str,
    kind: SpanKind,
    start: u64,
    end: u64,
    attributes: Vec<KeyValue>,
    failed: Option<&str>,
) {
    let span = Span {
        trace_id: parent.0.trace.into(),
        span_id: span_id().into(),
        parent_span_id: parent.0.id.into(),
        flags: SAMPLED,
        name: name.into(),
        kind: kind.into(),
        start_time_unix_nano: start,
        end_time_unix_nano: end,
        attributes,
        status: failed.map(failure),
        ..Default::default()
    };
    send(parent.0.hold.as_ref(), span);
}

/// A step under the current span that awaits, and so may move to another thread: it does not become
/// the current span. The caller ends it.
pub fn start_span(name: &str) -> Option<Ctx> {
    current().map(|parent| Ctx::child(Some(&parent), name, SpanKind::Internal))
}

/// A step under the current span, and the current one until it is dropped.
pub struct SpanGuard(Option<(Ctx, Entered)>);

pub fn span(name: &str) -> SpanGuard {
    SpanGuard(start_span(name).map(|ctx| (ctx.clone(), enter(ctx))))
}

impl Drop for SpanGuard {
    fn drop(&mut self) {
        if let Some((ctx, entered)) = self.0.take() {
            drop(entered);
            ctx.end();
        }
    }
}

/// Runs `f` as a step with these attributes, or as none when `name` is empty.
pub fn spanned<T>(name: &str, attributes: &[(&str, &str)], f: impl FnOnce() -> T) -> T {
    let _span = (!name.is_empty()).then(|| {
        let guard = span(name);
        for (key, value) in attributes {
            attr(key, value);
        }
        guard
    });
    f()
}

/// A step under the current span that ran from `start` to `end`.
pub fn record_span(name: &str, start: u64, end: u64) {
    if let Some(parent) = current() {
        finished(&parent, name, SpanKind::Internal, start, end, vec![], None);
    }
}

/// Sets an attribute of the current span.
pub fn attr(key: &str, value: &str) {
    if let Some(ctx) = current() {
        ctx.set(string(key, value));
    }
}

/// Sets an attribute of the request this runs for.
pub fn request_attr(key: &str, value: &str) {
    if let Some(ctx) = current().filter(Ctx::of_request) {
        ctx.outermost().set(string(key, value));
    }
}

/// A call an extension makes to another service, under the current span or in a trace of its own. It may
/// be held across an await.
pub struct ClientSpan(Ctx);

impl ClientSpan {
    pub fn start(name: &str) -> Option<Self> {
        enabled().then(|| Self(Ctx::child(current().as_ref(), name, SpanKind::Client)))
    }

    pub fn text(&self, key: &str, value: impl Into<String>) {
        self.0.set(string(key, value));
    }

    pub fn integer(&self, key: &str, value: i64) {
        self.0.set(int(key, value));
    }

    pub fn number(&self, key: &str, value: f64) {
        self.0.set(double(key, value));
    }

    pub fn error(&self, kind: &str, message: &str) {
        self.text("error.type", kind);
        self.0.fail(&Exception::without_frames(kind, message));
    }
}

impl Drop for ClientSpan {
    fn drop(&mut self) {
        self.0.end();
    }
}

/// Reports an exception that belongs to no request or task.
pub fn standalone(exception: &exception::Exception) {
    let ctx = Ctx::child(None, "exception", SpanKind::Internal);
    ctx.fail(exception);
    ctx.end();
}
