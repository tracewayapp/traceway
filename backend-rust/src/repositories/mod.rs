//! What the server stores and how it is read back. Nothing outside this folder and `db` has SQL.
//!
//! A repository is a module of functions about one kind of record. They take the connection to work on,
//! so whoever calls them decides which session it is and what belongs to one transaction.

pub mod telemetry;
pub mod transactional;
