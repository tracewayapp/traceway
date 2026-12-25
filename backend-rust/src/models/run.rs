//! What a server ran: the requests its endpoints answered and its tasks.

/// What a server runs and the dashboard lists by name.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Kind {
    Endpoint,
    Task,
}
