use super::*;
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

pub(super) fn combine(b: &BinaryExpr, mut lhs: Vector, mut rhs: Vector) -> Result<Vector> {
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
        return Ok(lhs);
    }
    if flip {
        std::mem::swap(&mut lhs, &mut rhs)
    }
    let mut index = BTreeMap::new();
    for (m, x) in rhs {
        if index.insert(signature(&m, matching), (m, x)).is_some() {
            return Err(validation("many-to-many matching not allowed"));
        }
    }
    let mut matched = BTreeSet::new();
    let mut output = vec![];
    for (mut m, x) in lhs {
        let key = if scalar {
            Labels::new()
        } else {
            signature(&m, matching)
        };
        let Some((other, y)) = index.get(&key) else {
            continue;
        };
        if !scalar && matches!(card, Card::OneToOne) && !matched.insert(key.clone()) {
            return Err(validation(
                "multiple matches for labels: many-to-one matching must be explicit",
            ));
        }
        let (l, r) = if flip { (*y, x) } else { (x, *y) };
        let compare = match op {
            "==" => Some(l == r),
            "!=" => Some(l != r),
            ">" => Some(l > r),
            "<" => Some(l < r),
            ">=" => Some(l >= r),
            "<=" => Some(l <= r),
            _ => None,
        };
        let v = if let Some(pass) = compare {
            if boolean {
                u8::from(pass) as f64
            } else if !pass {
                continue;
            } else if left_scalar {
                x
            } else {
                l
            }
        } else {
            match op {
                "+" => l + r,
                "-" => l - r,
                "*" => l * r,
                "/" => l / r,
                "%" => l % r,
                "^" => l.powf(r),
                "atan2" => l.atan2(r),
                _ => return Err(validation("unsupported binary operator")),
            }
        };
        if compare.is_none() || boolean {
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
        output.push((m, v))
    }
    Ok(output)
}
