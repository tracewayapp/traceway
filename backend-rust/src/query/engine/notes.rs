//! What the engine tells about a query besides its result.

use std::{collections::BTreeSet, fmt};

use chrono::{DateTime, SecondsFormat};

/// How many warnings, and how many infos, an answer carries.
const SHOWN: usize = 10;

#[derive(Default)]
pub struct Notes {
    warnings: BTreeSet<String>,
    infos: BTreeSet<String>,
    corrected: Option<Corrected>,
}

/// Classic histograms whose bucket counts `histogram_quantile` had to correct.
struct Corrected {
    first: i64,
    last: i64,
    range: Correction,
    count: usize,
}

/// The lowest and the highest bucket with fewer observations than the one before it, and the
/// largest such difference.
#[derive(Clone, Copy)]
pub struct Correction {
    pub lowest: f64,
    pub highest: f64,
    pub most: f64,
}

impl Notes {
    pub fn warn(&mut self, text: impl fmt::Display) {
        self.warnings.insert(format!("PromQL warning: {text}"));
    }

    pub fn inform(&mut self, text: impl fmt::Display) {
        self.infos.insert(format!("PromQL info: {text}"));
    }

    /// Adds warnings that are complete texts already.
    pub fn add_warnings(&mut self, texts: impl IntoIterator<Item = String>) {
        self.warnings.extend(texts);
    }

    pub fn check_quantile(&mut self, rank: f64) {
        if !(0. ..=1.).contains(&rank) {
            self.warn(format_args!(
                "quantile value should be between 0 and 1, got {rank}"
            ));
        }
    }

    pub fn corrected(&mut self, correction: Correction, time: i64) {
        let seen = self.corrected.get_or_insert(Corrected {
            first: time,
            last: time,
            range: correction,
            count: 0,
        });
        seen.first = seen.first.min(time);
        seen.last = seen.last.max(time);
        seen.range.lowest = seen.range.lowest.min(correction.lowest);
        seen.range.highest = seen.range.highest.max(correction.highest);
        seen.range.most = seen.range.most.max(correction.most);
        seen.count += 1;
    }

    /// The warnings and the infos.
    pub fn into_texts(mut self) -> (Vec<String>, Vec<String>) {
        self.infos.extend(self.corrected.map(|c| c.to_string()));
        (shown(self.warnings, "warning"), shown(self.infos, "info"))
    }
}

fn shown(notes: BTreeSet<String>, kind: &str) -> Vec<String> {
    let more = notes.len().saturating_sub(SHOWN);
    let mut texts: Vec<String> = notes.into_iter().take(SHOWN).collect();
    if more > 0 {
        texts.push(format!("{more} more {kind} annotations omitted"));
    }
    texts
}

impl fmt::Display for Corrected {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        let time = |milliseconds| {
            let time = DateTime::from_timestamp_millis(milliseconds).unwrap_or_default();
            time.to_rfc3339_opts(SecondsFormat::Secs, true)
        };
        write!(
            f,
            "PromQL info: input to histogram_quantile needed to be fixed for monotonicity (see https://prometheus.io/docs/prometheus/latest/querying/functions/#histogram_quantile), from buckets {} to {}, with a max diff of {}, over {} samples from {} to {}",
            self.range.lowest,
            self.range.highest,
            self.range.most,
            self.count,
            time(self.first),
            time(self.last),
        )
    }
}
