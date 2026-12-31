//! The ids of what spans become besides spans: the same each time a span is uploaded.

use sha1::{Digest, Sha1};
use uuid::{Builder, Uuid};

use crate::{
    error::{Result, internal},
    models::otlp::Span,
};

/// Makes the UUIDs that [`Uuid::new_v5`] makes in a project, but with what CPUs have for SHA-1.
pub struct Ids(Sha1);

impl Ids {
    pub fn of(project: &str) -> Result<Self> {
        let project = Uuid::parse_str(project).map_err(internal)?;
        Ok(Self(Sha1::new_with_prefix(project)))
    }

    /// The id for a span with valid ids.
    pub fn id(&self, span: &Span) -> Uuid {
        let mut name = [0; 24];
        name[..16].copy_from_slice(span.trace_id);
        name[16..].copy_from_slice(span.span_id);
        let hash = self.0.clone().chain_update(name).finalize();
        let mut id = [0; 16];
        id.copy_from_slice(&hash[..16]);
        Builder::from_sha1_bytes(id).into_uuid()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_span_has_the_version_5_id_of_its_ids() {
        let project = Uuid::new_v4();
        let span = Span {
            trace_id: &[7; 16],
            span_id: &[9; 8],
            ..Span::default()
        };
        let name = [&[7; 16][..], &[9; 8]].concat();
        let id = Ids::of(&project.to_string()).unwrap().id(&span);
        assert_eq!(id, Uuid::new_v5(&project, &name));
    }
}
