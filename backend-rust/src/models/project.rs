//! Projects and who may do what in them.

/// The project of a request, as far as its sender may see it.
#[derive(Clone)]
pub struct Project {
    pub id: String,
    pub org: i64,
    pub readonly: bool,
}
