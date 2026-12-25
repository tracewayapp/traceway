//! What every request passes before and after its handler, and what handlers take from a request.

pub mod admission;
pub mod auth;
pub mod body;
pub mod cors;
pub mod endpoint;
pub mod extract;
pub mod limits;
pub mod method;
pub mod observe;
pub mod origin;
pub mod passwords;
pub mod proxies;
pub mod security_headers;
