//! What an organization may ingest, and what each upload used of it.
use super::{Exception, INSTALLED, Permission, Report};
use crate::{monitoring, unwind};
use std::cell::RefCell;

pub(crate) fn permission(org: Option<i64>) -> Permission {
    match (
        INSTALLED.get().and_then(|e| e.ingest_permission.as_ref()),
        org,
    ) {
        (Some(hook), Some(org)) => hook(org),
        _ => super::ALL,
    }
}

/// Tracks what one ingest upload may store and reports it to registered report hooks on commit.
pub struct Upload {
    pub allowed: Permission,
    report: Option<RefCell<Report>>,
}

impl Upload {
    pub fn new(org: Option<i64>, project: &str) -> Self {
        let has_hooks = INSTALLED
            .get()
            .is_some_and(|e| !e.report.is_empty() || e.ingest_permission.is_some());
        Self {
            allowed: permission(org),
            report: org.filter(|_| has_hooks).map(|organization_id| {
                RefCell::new(Report {
                    organization_id,
                    project_id: project.into(),
                    ..Default::default()
                })
            }),
        }
    }

    fn note(&self, f: impl FnOnce(&mut Report)) {
        if let Some(report) = &self.report {
            f(&mut report.borrow_mut())
        }
    }

    pub fn limited(&self) {
        if let Some(report) = &self.report {
            monitoring::count(
                "traceway.ingest.rate_limited",
                1,
                &[("org_id", &report.borrow().organization_id.to_string())],
            );
        }
    }

    pub fn endpoint(&self) {
        self.note(|r| r.endpoint_count += 1)
    }

    pub fn task(&self) {
        self.note(|r| r.task_count += 1)
    }

    pub fn recording(&self, bytes: usize) {
        self.note(|r| {
            r.recording_count += 1;
            r.recording_bytes += bytes;
        })
    }

    pub fn exception(&self, hash: &str, stack: &str, version: &str, message: bool) {
        self.note(|r| {
            r.error_count += 1;
            r.exceptions.push(Exception {
                project_id: r.project_id.clone(),
                exception_hash: hash.into(),
                stack_trace: stack.into(),
                app_version: version.into(),
                is_message: message,
            })
        })
    }

    /// Reports an upload that was stored, whose rows weigh `telemetry_bytes`.
    pub fn stored(self, telemetry_bytes: usize) {
        let Some(ext) = INSTALLED.get() else {
            return;
        };
        if ext.report.is_empty() {
            return;
        }
        let Some(report) = self.report else {
            return;
        };
        let mut report = report.into_inner();
        if self.allowed.data {
            report.telemetry_bytes = telemetry_bytes;
        }
        if report.telemetry_bytes > 0 || report.error_count > 0 || report.recording_count > 0 {
            for hook in &ext.report {
                let _ = unwind::tick(|| hook(report.clone()));
            }
        }
    }
}
