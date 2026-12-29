//! Opening, migrating and pooling the databases, and the words in which their SQL differs.

pub mod dialect;
#[cfg(not(feature = "pgch"))]
pub mod embedded;
pub mod peers;
pub mod pool;
#[cfg(feature = "pgch")]
pub mod remote;
#[cfg(not(feature = "pgch"))]
pub mod reset;
pub mod telemetry;
#[cfg(not(feature = "pgch"))]
pub mod together;
pub mod upcoming;
#[cfg(not(feature = "pgch"))]
pub mod views;
