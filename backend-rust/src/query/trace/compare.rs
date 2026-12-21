use super::*;

const MAX_COMPARE_ATTRIBUTES: usize = 100;
pub(super) const MAX_COMPARE_VALUES: usize = 100;
pub(super) const COMPARE_TYPE_LABEL: &str = "__meta_type";

/// Counts, per time step, the spans of the selection and of the baseline that
/// hold each value of each attribute, and how many hold the attribute at all.
#[derive(Clone, Debug, Default)]
pub(super) struct Comparison {
    attributes: HashSet<String>,
    counts: HashMap<(&'static str, String), HashMap<String, i64>>,
}

/// The intrinsics compare() counts, by their TraceQL names: the others are
/// unique per span, measures, or properties of the whole trace.
const COMPARE_INTRINSICS: [(&str, Intrinsic); 6] = [
    ("span:name", Intrinsic::Name),
    ("span:status", Intrinsic::Status),
    ("span:statusMessage", Intrinsic::StatusMessage),
    ("span:kind", Intrinsic::Kind),
    ("instrumentation:name", Intrinsic::ScopeName),
    ("instrumentation:version", Intrinsic::ScopeVersion),
];

impl Comparison {
    pub(super) fn new(m: &MetricsAggregate) -> Option<Comparison> {
        (m.func == "compare").then(Comparison::default)
    }

    fn count(
        &mut self,
        store: &mut MetricStore,
        side: &'static str,
        key: &str,
        v: Value,
        k: usize,
    ) -> Result<(), Error> {
        if v.is_nil() {
            return Ok(());
        }
        let attr = (side, key.to_string());
        if !self.counts.contains_key(&attr) {
            if !self.attributes.contains(key) && self.attributes.len() >= MAX_COMPARE_ATTRIBUTES {
                return Ok(());
            }
            self.attributes.insert(key.to_string());
        }
        let counts = self.counts.entry(attr).or_default();
        let total = [
            Label {
                key: COMPARE_TYPE_LABEL.into(),
                value: Value::string(format!("{side}_total")),
            },
            Label {
                key: key.into(),
                value: Value::default(),
            },
        ];
        store.cell(&total, k)?.count += 1;
        if v.k == Kind::Array {
            return Ok(());
        }
        let vk = v.key();
        if counts.get(&vk).is_none_or(|n| *n == 0) && counts.len() >= MAX_COMPARE_VALUES {
            return Ok(());
        }
        let value = [
            Label {
                key: COMPARE_TYPE_LABEL.into(),
                value: Value::string(side),
            },
            Label {
                key: key.into(),
                value: v,
            },
        ];
        store.cell(&value, k)?.count += 1;
        *counts.entry(vk).or_default() += 1;
        Ok(())
    }

    pub(super) fn observe(
        &mut self,
        ctx: &Ctx,
        m: &MetricsAggregate,
        store: &mut MetricStore,
        t: &Trace,
        mut b: Bound,
        k: usize,
    ) -> Result<(), Error> {
        let s = &t.spans[b.span];
        let mut side = "baseline";
        if m.selection
            .as_ref()
            .is_some_and(|f| f.matches(ctx, t, &mut b))
        {
            let start = s.start() as i64;
            if !m.has_window || start > m.selection_start && start <= m.selection_end {
                side = "selection";
            }
        }
        ctx.check()?;
        let scope = Scope::span(t, b.span);
        for (text, intrinsic) in COMPARE_INTRINSICS {
            let v = scope.intrinsic(intrinsic);
            if v.k != Kind::String || !v.s.is_empty() {
                self.count(store, side, text, v, k)?;
            }
        }
        // Preserve encounter order for admission but resolve repeated keys the
        // same way as the evaluator before counting each span once.
        let mut keys: Vec<String> = Vec::new();
        let mut values: HashMap<String, Option<&AnyValue>> = HashMap::new();
        let scopes: [(&str, &[KeyValue]); 3] = [
            ("span.", &s.s.attributes),
            ("resource.", &s.resource),
            (
                "instrumentation.",
                s.scope.as_ref().map_or(&[], |scope| &scope.attributes),
            ),
        ];
        for (prefix, attrs) in scopes {
            for kv in attrs {
                ctx.check()?;
                if kv.key == DEBUG_IDS_ATTRIBUTE {
                    continue;
                }
                let key = format!("{prefix}{}", kv.key);
                if !self.attributes.contains(&key) {
                    if self.attributes.len() >= MAX_COMPARE_ATTRIBUTES
                        || kv.value.as_ref().is_none_or(|v| v.value.is_none())
                    {
                        continue;
                    }
                    self.attributes.insert(key.clone());
                }
                if !values.contains_key(&key) {
                    keys.push(key.clone());
                }
                values.insert(key, kv.value.as_ref());
            }
        }
        for key in keys {
            ctx.check()?;
            let v = match key.as_str() {
                "resource.service.name" => s.resource_attribute("service.name").unwrap_or_default(),
                _ => Value::from_any(values[&key]),
            };
            self.count(store, side, &key, v, k)?;
        }
        Ok(())
    }

    /// Keeps, per side and attribute, the top values held by the most spans, and
    /// every total.
    pub(super) fn series<'a>(
        &self,
        m: &MetricsAggregate,
        store: &'a MetricStore,
    ) -> HashMap<&'a String, &'a SeriesAcc> {
        let mut keep: HashSet<(&str, &str, &str)> = HashSet::new();
        for ((side, key), counts) in &self.counts {
            let mut ranked: Vec<(&String, &i64)> = counts.iter().collect();
            ranked.sort_by(|a, b| b.1.cmp(a.1).then_with(|| a.0.cmp(b.0)));
            for (vk, _) in ranked.into_iter().take(m.top_n) {
                keep.insert((side, key, vk));
            }
        }
        store
            .series
            .iter()
            .filter(|(_, acc)| {
                let (side, label) = (&acc.labels[0].value.s, &acc.labels[1]);
                label.value.is_nil() || keep.contains(&(side, &label.key, &label.value.key()))
            })
            .collect()
    }
}
