// Prometheus' PromQL parser (v0.316.0), for its error texts and positions and
// for the selectors it accepts; evaluation still uses promql-parser.
mod lex;
mod parse;
#[rustfmt::skip]
mod tables;

pub use parse::{Mark, evaluable, expression, marks, selector_matchers, unquote};
