//! Arithmetic. A text that is no number counts as 0.

use super::{Function, Value, float, integer};

pub fn named(name: &str) -> Option<Function> {
    let function: Function = match name {
        "int" => |_, args| Ok(integer(args, 0)?.into()),
        "float64" => |_, args| Ok(float(args, 0)?.into()),
        "add" => |_, args| exact(args, i64::checked_add),
        "sub" => |_, args| exact(args, i64::checked_sub),
        "mul" => |_, args| exact(args, i64::checked_mul),
        "div" => |_, args| exact(args, |a, b| if b == 0 { Some(0) } else { a.checked_div(b) }),
        "mod" => |_, args| {
            exact(args, |a, b| {
                Some(if b == 0 { 0 } else { a.wrapping_rem(b) })
            })
        },
        "max" => |_, args| exact(args, |a, b| Some(a.max(b))),
        "min" => |_, args| exact(args, |a, b| Some(a.min(b))),
        "addf" => |_, args| Ok((float(args, 0)? + float(args, 1)?).into()),
        "subf" => |_, args| Ok((float(args, 0)? - float(args, 1)?).into()),
        "mulf" => |_, args| Ok((float(args, 0)? * float(args, 1)?).into()),
        "divf" => |_, args| Ok((float(args, 0)? / float(args, 1)?).into()),
        "maxf" => |_, args| Ok(float(args, 0)?.max(float(args, 1)?).into()),
        "minf" => |_, args| Ok(float(args, 0)?.min(float(args, 1)?).into()),
        "ceil" => |_, args| Ok(float(args, 0)?.ceil().into()),
        "floor" => |_, args| Ok(float(args, 0)?.floor().into()),
        "round" => |_, args| Ok(float(args, 0)?.round().into()),
        _ => return None,
    };
    Some(function)
}

fn exact(args: &[Value], operation: fn(i64, i64) -> Option<i64>) -> Result<Value, String> {
    let result = operation(integer(args, 0)?, integer(args, 1)?);
    result
        .map(Value::from)
        .ok_or_else(|| "integer overflow".into())
}
