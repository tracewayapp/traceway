use super::*;
use metrics::histogram::Histogram;
use parser::{BinaryExpr, VectorMatchCardinality as Card, value::ValueType};

fn signature(labels: &Labels, matching: Option<&LabelModifier>) -> Labels {
    labels
        .iter()
        .filter(|(k, _)| match matching {
            Some(LabelModifier::Include(keys)) => keys.labels.contains(k),
            Some(LabelModifier::Exclude(keys)) => *k != "__name__" && !keys.labels.contains(k),
            None => *k != "__name__",
        })
        .map(|(k, v)| (k.clone(), v.clone()))
        .collect()
}

fn text(labels: &Labels) -> String {
    let legacy = |k: &str| {
        !k.is_empty()
            && !k.starts_with(|c: char| c.is_ascii_digit())
            && k.bytes().all(|c| c.is_ascii_alphanumeric() || c == b'_')
    };
    let pairs = labels.iter().map(|(k, v)| {
        let value = params::quote(v.as_bytes());
        if legacy(k) {
            format!("{k}={value}")
        } else {
            format!("{}={value}", params::quote(k.as_bytes()))
        }
    });
    format!("{{{}}}", pairs.collect::<Vec<_>>().join(", "))
}

#[derive(Clone)]
pub(super) enum Cell {
    Float(f64),
    Hist(Box<Histogram>),
}
impl Cell {
    fn kind(&self) -> &'static str {
        match self {
            Cell::Float(_) => "float",
            Cell::Hist(_) => "histogram",
        }
    }
}
/// The value of an operation, and whether its comparison holds. `None` when the operator does not
/// take such a pair of types.
fn apply(op: &str, l: &Cell, r: &Cell) -> Result<Option<(Cell, bool)>> {
    let with = |h: &Histogram, change: fn(&mut Histogram, f64), k: f64| {
        let mut h = Box::new(h.clone());
        change(&mut h, k);
        Ok(Some((Cell::Hist(h), true)))
    };
    let (l, r) = match (l, r) {
        (Cell::Float(l), Cell::Float(r)) => (*l, *r),
        (Cell::Hist(h), Cell::Float(k)) | (Cell::Float(k), Cell::Hist(h)) if op == "*" => {
            return with(h, Histogram::scale, *k);
        }
        (Cell::Hist(h), Cell::Float(k)) if op == "/" => return with(h, Histogram::divide, *k),
        (Cell::Hist(a), Cell::Hist(b)) if matches!(op, "+" | "-") => {
            let (mut a, mut b) = (a.clone(), b.clone());
            if op == "-" {
                b.scale(-1.)
            }
            a.merge(*b);
            return Ok(Some((Cell::Hist(a), true)));
        }
        (Cell::Hist(a), Cell::Hist(b)) if matches!(op, "==" | "!=") => {
            let same = engine::hist::same(a, b);
            return Ok(Some((Cell::Hist(a.clone()), same == (op == "=="))));
        }
        _ => return Ok(None),
    };
    let compared = |pass| Ok(Some((Cell::Float(l), pass)));
    let value = match op {
        "==" => return compared(l == r),
        "!=" => return compared(l != r),
        ">" => return compared(l > r),
        "<" => return compared(l < r),
        ">=" => return compared(l >= r),
        "<=" => return compared(l <= r),
        "+" => l + r,
        "-" => l - r,
        "*" => l * r,
        "/" => l / r,
        "%" => l % r,
        "^" => l.powf(r),
        "atan2" => l.atan2(r),
        _ => return Err(validation("unsupported binary operator")),
    };
    Ok(Some((Cell::Float(value), true)))
}

pub(super) type Cells = Vec<(Labels, Cell)>;
/// The result of an operator, and what to tell about pairs it dropped because it does not take them.
pub(super) fn combine(
    b: &BinaryExpr,
    mut lhs: Cells,
    mut rhs: Cells,
) -> Result<(Cells, Option<String>)> {
    let op = b.op.to_string();
    let op = op.as_str();
    let modifier = b.modifier.as_ref();
    if modifier.is_some_and(|m| m.fill_values.lhs.is_some() || m.fill_values.rhs.is_some()) {
        return Err(validation("unsupported vector fill"));
    }
    let matching = modifier.and_then(|m| m.matching.as_ref());
    let card = modifier.map_or(&Card::OneToOne, |m| &m.card);
    let boolean = modifier.is_some_and(|m| m.return_bool);
    let left_scalar = b.lhs.value_type() == ValueType::Scalar;
    let scalar = left_scalar || b.rhs.value_type() == ValueType::Scalar;
    let flip = left_scalar || matches!(card, Card::OneToMany(_));
    if matches!(op, "and" | "or" | "unless") {
        if op == "or" {
            let keys: BTreeSet<_> = lhs.iter().map(|(m, _)| signature(m, matching)).collect();
            lhs.extend(
                rhs.into_iter()
                    .filter(|(m, _)| !keys.contains(&signature(m, matching))),
            );
        } else {
            let keys: BTreeSet<_> = rhs.iter().map(|(m, _)| signature(m, matching)).collect();
            lhs.retain(|(m, _)| keys.contains(&signature(m, matching)) == (op == "and"));
        }
        return Ok((lhs, None));
    }
    if lhs.is_empty() || rhs.is_empty() {
        return Ok((vec![], None));
    }
    if flip {
        std::mem::swap(&mut lhs, &mut rhs)
    }
    let comparison = matches!(op, "==" | "!=" | ">" | "<" | ">=" | "<=");
    let mut index: BTreeMap<Labels, (Labels, Cell)> = BTreeMap::new();
    for (m, x) in rhs {
        let key = signature(&m, matching);
        if let Some((other, _)) = index.get(&key) {
            let side = if matches!(card, Card::OneToMany(_)) {
                "left"
            } else {
                "right"
            };
            let (mut first, mut second) = (text(&m), text(other));
            if first > second {
                std::mem::swap(&mut first, &mut second);
            }
            return Err(validation(&format!(
                "found duplicate series for the match group {} on the {side} hand-side of the operation: [{first}, {second}];many-to-many matching not allowed: matching labels must be unique on one side",
                text(&key)
            )));
        }
        index.insert(key, (m, x));
    }
    let mut matched = BTreeSet::new();
    let mut output = vec![];
    let mut dropped = None;
    for (mut m, x) in lhs {
        let key = if scalar {
            Labels::new()
        } else {
            signature(&m, matching)
        };
        let Some((other, y)) = index.get(&key) else {
            continue;
        };
        let (l, r) = if flip { (y, &x) } else { (&x, y) };
        let Some((mut value, keep)) = apply(op, l, r)? else {
            dropped = Some(format!(
                "PromQL info: incompatible sample types encountered for binary operator \"{op}\": {} {op} {}",
                l.kind(),
                r.kind()
            ));
            continue;
        };
        if boolean {
            value = Cell::Float(u8::from(keep) as f64)
        } else if comparison && left_scalar {
            value = x
        }
        if !comparison || boolean {
            m.remove("__name__");
        }
        if !scalar {
            if matches!(card, Card::OneToOne)
                && let Some(modifier) = matching
            {
                match modifier {
                    LabelModifier::Include(_) => m.retain(|k, _| key.contains_key(k)),
                    LabelModifier::Exclude(keys) => m.retain(|k, _| !keys.labels.contains(k)),
                }
            }
            if let Some(keys) = card.labels() {
                for name in &keys.labels {
                    if let Some(value) = other.get(name) {
                        m.insert(name.clone(), value.clone());
                    } else {
                        m.remove(name);
                    }
                }
            }
        }
        if !scalar {
            let one = matches!(card, Card::OneToOne);
            let group = if one { Labels::new() } else { m.clone() };
            if !matched.insert((key, group)) {
                return Err(validation(if one {
                    "multiple matches for labels: many-to-one matching must be explicit (group_left/group_right)"
                } else {
                    "multiple matches for labels: grouping labels must ensure unique matches"
                }));
            }
        }
        if keep || boolean {
            output.push((m, value))
        }
    }
    Ok((output, dropped))
}
