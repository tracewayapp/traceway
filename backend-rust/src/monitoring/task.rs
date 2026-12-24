//! One pass of a background worker as a trace of its own.

use std::fmt::Display;

use super::{
    exception::Exception,
    export::enabled,
    span::{Ctx, Root, within},
    wire::string,
};

/// The pass that is running.
pub struct Task(Option<Ctx>);

/// Runs one pass.
pub fn task<T>(name: &str, f: impl FnOnce(&Task) -> T) -> T {
    struct End(Ctx);
    impl Drop for End {
        fn drop(&mut self) {
            self.0.end();
        }
    }
    let ctx = enabled().then(|| Ctx::root(Root::Task, name, vec![], None, true));
    // Dropped after the pass, also when it panics.
    let _end = ctx.clone().map(End);
    let task = Task(ctx.clone());
    within(ctx, || f(&task))
}

impl Task {
    /// The pass found nothing to do: it is not reported unless it failed.
    pub fn skip(&self) {
        if let Some(ctx) = &self.0 {
            ctx.idle();
        }
    }

    /// The pass failed: with the last internal error made during it, else with `error`.
    pub fn fail(&self, error: impl Display) {
        if let Some(ctx) = &self.0 {
            let exception = ctx
                .last_error()
                .unwrap_or_else(|| Exception::here(&error.to_string()));
            ctx.fail(&exception);
        }
    }

    #[cfg_attr(test, expect(dead_code, reason = "only the runner uses it"))]
    pub fn set(&self, key: &str, value: &str) {
        if let Some(ctx) = &self.0 {
            ctx.set(string(key, value));
        }
    }

    /// Takes the outcome of the pass, where `Ok(false)` found nothing to do.
    pub fn outcome<E: Display>(&self, result: &Result<bool, E>) {
        match result {
            Ok(true) => {}
            Ok(false) => self.skip(),
            Err(e) => self.fail(e),
        }
    }
}
