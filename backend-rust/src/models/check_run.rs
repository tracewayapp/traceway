//! The runs of monitors that wait for an executor.

/// A run that an executor claimed.
pub struct Claim {
    pub id: i64,
    pub owner: String,
    pub check: i64,
    pub project: String,
    pub scheduled_for: String,
}

/// A run that nobody executed in time.
pub struct Missed {
    pub run: i64,
    pub check: i64,
    pub project: String,
    pub kind: String,
    pub scheduled_for: String,
}
