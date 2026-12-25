//! Makes the stacks of an upload readable with the symbols of its project.

use std::{cell::RefCell, collections::HashMap};

use opentelemetry_proto::tonic::{common::v1::KeyValue, trace::v1::Span};

use super::{MESSAGE, STACK, TYPE, field, stack};
use crate::{
    ingest::{attributes::attrs, spans::classify::has_exception, string_attr},
    symbols,
};

type Fields = std::collections::BTreeMap<String, String>;

const LANGUAGE: &str = "telemetry.sdk.language";

/// Whose stacks need symbols, and which.
#[derive(Clone, Copy, PartialEq, Eq, Hash)]
enum Platform {
    JavaScript,
    Android,
    Ios,
    Dart,
    Other,
}

/// The stacks an upload was already asked for. Symbols may have to come from a bucket, so they are
/// looked up before the store is taken, which would wait for them with every other upload.
#[derive(Default)]
pub struct Resolved(RefCell<HashMap<Lookup, String>>);

#[derive(Clone, PartialEq, Eq, Hash)]
struct Lookup {
    platform: Platform,
    /// The debug ids of a JavaScript stack, or the build of an Android one.
    build: Vec<(String, String)>,
    stack: String,
}

impl Resolved {
    fn get(&self, lookup: Lookup, resolve: impl FnOnce(&str) -> String) -> String {
        if let Some(known) = self.0.borrow().get(&lookup) {
            return known.clone();
        }
        let resolved = resolve(&lookup.stack);
        self.0.borrow_mut().insert(lookup, resolved.clone());
        resolved
    }
}

/// The stacks of one resource and scope.
#[derive(Clone, Copy)]
pub struct Stacks<'a> {
    pub resolved: &'a Resolved,
    pub symbols_enabled: bool,
    pub project: &'a str,
    pub scope: &'a str,
    pub resource: &'a [KeyValue],
}

/// The time and the attributes of each exception on a span. Some SDKs describe one on the span
/// itself.
pub fn exceptions(span: &Span) -> impl Iterator<Item = (u64, &[KeyValue])> {
    let events = span.events.iter().filter(|event| event.name == "exception");
    let own = (events.clone().next().is_none() && has_exception(&span.attributes))
        .then_some((span.start_time_unix_nano, span.attributes.as_slice()));
    events
        .map(|event| (event.time_unix_nano, event.attributes.as_slice()))
        .chain(own)
}

impl Stacks<'_> {
    /// Looks up what `of_event` answers for the exceptions of a span.
    pub fn look_up_span(&self, span: &Span) {
        if self.symbols_enabled {
            for (_, raw) in exceptions(span) {
                self.of_event(span, raw);
            }
        }
    }

    /// Looks up what storing a log record asks for.
    pub fn look_up_record(&self, event: &str, raw: &[KeyValue]) {
        if self.symbols_enabled && !string_attr(raw, STACK).is_empty() {
            let mut fields = attrs(raw);
            self.symbolicate_record(&mut fields, raw);
            if event == "exception" {
                self.of_record(&fields);
            }
            self.retrace_record(&mut fields);
        }
    }

    /// The stack of an exception on a span, as its issue shows it.
    pub fn of_event(&self, span: &Span, raw: &[KeyValue]) -> String {
        let [exception, message, stack] = [TYPE, MESSAGE, STACK].map(|key| string_attr(raw, key));
        let stack = stack::honeycomb(exception, message, raw).unwrap_or_else(|| {
            let frames = stack::android_frames(raw).filter(|_| stack.is_empty());
            stack::format(exception, message, frames.as_deref().unwrap_or(stack))
        });
        let debug_ids = symbols::ids(&[raw, &span.attributes, self.resource]);
        self.resolve_app(self.resolve_js(stack, debug_ids))
    }

    /// The stack of a log record that `symbolicate_record` went over, as its issue shows it.
    pub fn of_record(&self, fields: &Fields) -> String {
        let [exception, message, stack] = [TYPE, MESSAGE, STACK].map(|key| field(fields, key));
        self.resolve_app(stack::format(exception, message, stack))
    }

    fn language(&self) -> &str {
        string_attr(self.resource, LANGUAGE)
    }

    fn platform(&self) -> Platform {
        match self.language().trim().to_lowercase().as_str() {
            "webjs" | "nodejs" | "javascript" | "typescript" => Platform::JavaScript,
            "android" | "java" | "kotlin" => Platform::Android,
            "ios" | "swift" => Platform::Ios,
            "dart" => Platform::Dart,
            _ => Platform::Other,
        }
    }

    fn resolve_js(&self, stack: String, debug_ids: Option<Fields>) -> String {
        if !symbols::js(self.language(), self.scope) {
            return stack;
        }
        let canonical = symbols::canonicalize(&stack);
        if !self.symbols_enabled {
            return canonical;
        }
        let lookup = Lookup {
            platform: Platform::JavaScript,
            build: debug_ids
                .iter()
                .flatten()
                .map(|(k, v)| (k.clone(), v.clone()))
                .collect(),
            stack: canonical,
        };
        self.resolved.get(lookup, |stack| {
            symbols::resolve(self.project, stack, debug_ids.as_ref())
        })
    }

    fn resolve_app(&self, stack: String) -> String {
        let platform = self.platform();
        if !self.symbols_enabled || matches!(platform, Platform::JavaScript | Platform::Other) {
            return stack;
        }
        let build = string_attr(self.resource, "app.debug.proguard_uuid");
        let lookup = Lookup {
            platform,
            build: vec![(String::new(), build.to_owned())],
            stack,
        };
        self.resolved.get(lookup, |stack| match platform {
            Platform::Android => symbols::android(self.project, build, stack),
            Platform::Dart => symbols::dwarf::resolve(self.project, stack, "dart"),
            _ => symbols::dwarf::resolve(self.project, stack, "ios"),
        })
    }

    /// Stores the language with an exception whose stack is shown by language.
    pub fn mark_language(&self, attributes: &mut Fields) {
        if matches!(self.platform(), Platform::JavaScript | Platform::Android) {
            attributes.insert(LANGUAGE.into(), self.language().to_owned());
        }
    }

    /// A stored log record carries its exception's stack symbolicated, as the issue shows it.
    pub fn symbolicate_record(&self, fields: &mut Fields, raw: &[KeyValue]) {
        let Some(stack) = fields.get_mut(STACK).filter(|stack| !stack.is_empty()) else {
            return;
        };
        let debug_ids = symbols::ids(&[raw, self.resource]);
        let resolved = self.resolve_js(std::mem::take(stack), debug_ids);
        *stack = if self.platform() == Platform::Ios {
            self.resolve_app(resolved)
        } else {
            resolved
        };
    }

    /// R8 retraces the type and the frames of a stored record together; the issue keeps its own
    /// formatted trace. Says whether that changed anything.
    pub fn retrace_record(&self, fields: &mut Fields) -> bool {
        let stack = field(fields, STACK);
        if stack.is_empty() || !self.symbols_enabled || self.platform() != Platform::Android {
            return false;
        }
        let exception = Some(field(fields, TYPE)).filter(|name| !name.contains(['\r', '\n']));
        let exception = exception.unwrap_or_default();
        let text = format!("{exception}\n{stack}");
        let retraced = self.resolve_app(text.clone());
        let Some((line, trace)) = retraced
            .split_once('\n')
            .filter(|(_, trace)| retraced != text && !trace.is_empty())
        else {
            return false;
        };
        let known_type = !exception.is_empty() && !line.is_empty();
        fields.insert(STACK.into(), trace.into());
        if known_type {
            fields.insert(TYPE.into(), line.into());
        }
        true
    }
}
