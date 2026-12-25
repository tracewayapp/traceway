//! What the filter bar needs: comparing built-in fields, suggesting what to filter by, and keeping
//! a set of filters under a name.

mod chips;
mod saved;
mod suggest;

use crate::{
    error::{Result, validation},
    models::filter::FieldFilter,
};

pub use saved::{routes, same_name};
pub use suggest::suggestions;

const MAX_FILTERS: usize = 20;

pub fn check_count(filters: &[FieldFilter]) -> Result<()> {
    if filters.len() > MAX_FILTERS {
        return Err(validation(&format!(
            "A search takes at most {MAX_FILTERS} filters on built-in fields."
        )));
    }
    Ok(())
}
