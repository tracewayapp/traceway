//! The cookies of a request.

use axum::http::{HeaderMap, header};

use super::pending::COOKIE;

pub fn cookies(headers: &HeaderMap) -> impl Iterator<Item = (&str, &str)> {
    let cookies = headers.get(header::COOKIE);
    cookies
        .and_then(|cookies| cookies.to_str().ok())
        .unwrap_or_default()
        .split(';')
        .filter_map(|cookie| cookie.trim().split_once('='))
}

/// The cookies of a request, without the one of a sign-in that was started and not finished.
pub fn other_cookies(headers: &HeaderMap) -> String {
    let others = cookies(headers).filter(|(name, _)| *name != COOKIE);
    others
        .map(|(name, value)| format!("{name}={value}"))
        .collect::<Vec<_>>()
        .join("; ")
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::services::sso::pending;

    #[test]
    fn a_pending_sign_in_is_not_among_the_other_cookies() {
        let mut headers = HeaderMap::new();
        assert_eq!(other_cookies(&headers), "");
        let sent = format!("a=1; {}=secret==;b=x=y", pending::COOKIE);
        headers.insert(header::COOKIE, sent.parse().unwrap());
        assert_eq!(other_cookies(&headers), "a=1; b=x=y");
        assert!(cookies(&headers).any(|cookie| cookie == (pending::COOKIE, "secret==")));
    }
}
