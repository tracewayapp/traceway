//! What the filter bar needs: comparing built-in fields, suggesting what to filter by, and keeping
//! a set of filters under a name.

mod chips;
mod field;
mod saved;
mod suggest;

pub use field::{FieldFilter, Operator, check_count};
pub use saved::{routes, same_name};
pub use suggest::{Listing, Source, Suggest, Suggestions};
