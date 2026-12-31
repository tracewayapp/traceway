//! Requests to the endpoints of an application.

#[derive(Debug, Default)]
pub struct RequestCounts {
    pub total: i64,
    pub failed: i64,
    pub satisfied: i64,
    pub tolerated: i64,
}

impl RequestCounts {
    pub fn failure_rate(&self) -> f64 {
        100. * self.failed as f64 / self.total as f64
    }

    pub fn apdex(&self) -> f64 {
        (self.satisfied as f64 + self.tolerated as f64 / 2.) / self.total as f64
    }
}
