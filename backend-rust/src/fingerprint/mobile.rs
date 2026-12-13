use super::*;
macro_rules! pattern {
    ($name:ident,$expr:literal) => {
        static $name: LazyLock<Regex> = LazyLock::new(|| Regex::new($expr).unwrap());
    };
}
pattern!(
    NATIVE,
    r"^[\t\n\f\r ]*(?:native:[\t\n\f\r ]*)?#[0-9]+[\t\n\f\r ]+pc[\t\n\f\r ]+([0-9a-fA-F]+)[\t\n\f\r ]+(.+?)[\t\n\f\r ]*$"
);
pattern!(
    JAVA,
    r"^[\t\n\f\r ]*at[\t\n\f\r ]+([a-zA-Z0-9_$.<>-]+)\([^)]*\)[\t\n\f\r ]*$"
);
pattern!(
    WIRE,
    r"^[\t\n\f\r ]*#[0-9]+[\t\n\f\r ]+([0-9a-fA-F]{8}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{12})[\t\n\f\r ]+0x([0-9a-fA-F]+)[\t\n\f\r ]*(.*)$"
);
pattern!(
    RESOLVED,
    r"^[\t\n\f\r ]*#[0-9]+[\t\n\f\r ]+(.+?)[\t\n\f\r ]+\((.+)\)[\t\n\f\r ]*$"
);
pattern!(
    IMAGE,
    r"^[\t\n\f\r ]*#[0-9]+[\t\n\f\r ]+([^\t\n\f\r ].*?)\+0x([0-9a-fA-F]+)[\t\n\f\r ]*$"
);
pattern!(OFFSET, r"\+(?:0x[0-9a-fA-F]+|[0-9]+)$");
pattern!(METHOD, r"^[a-zA-Z0-9_$]+(?:\.[a-zA-Z0-9_$<>-]+)+$");
pattern!(HEX, r"0x[0-9a-fA-F]+");
pattern!(NUMBER, r"[0-9]+");

fn java_app(name: &str) -> bool {
    !JAVA_SYSTEM.iter().any(|prefix| name.starts_with(prefix))
}
fn split_native(mut rest: &str) -> (&str, &str) {
    let mut symbol = "";
    while rest.ends_with(')') {
        let mut depth = 0;
        let Some((pos, _)) = rest.char_indices().rev().find(|(_, ch)| {
            match ch {
                ')' => depth += 1,
                '(' => depth -= 1,
                _ => {}
            }
            depth == 0
        }) else {
            break;
        };
        if pos == 0 {
            break;
        }
        let group = rest[pos + 1..rest.len() - 1].trim();
        if !group.starts_with("BuildId:") && !group.starts_with("offset 0x") && group != "deleted" {
            if !symbol.is_empty() {
                break;
            }
            symbol = OFFSET.find(group).map_or(group, |m| &group[..m.start()]);
        }
        rest = rest[..pos].trim()
    }
    (rest, symbol)
}
fn image(name: &str, offset: &str, resolved: bool) -> (String, bool, bool) {
    let name = name.trim();
    if name.is_empty() || name == "<unknown>" {
        return ("<unknown>".into(), false, true);
    }
    if resolved
        || IOS_SYSTEM.contains(&name)
        || name.starts_with("libswift")
        || (name.starts_with("lib") && name.ends_with(".dylib"))
    {
        return (name.into(), false, true);
    }
    (
        format!(
            "{name}+0x{}",
            offset.trim_start_matches('0').to_ascii_lowercase()
        ),
        true,
        false,
    )
}
fn frame(line: &str, resolved: bool) -> Option<(String, bool, bool)> {
    if let Some(m) = NATIVE.captures(line) {
        let (path, symbol) = split_native(&m[2]);
        let name = path
            .rsplit(['/', '!'])
            .next()
            .filter(|n| !n.is_empty() && !path.starts_with('['))
            .unwrap_or(path);
        let app = path.starts_with("/data/") || path.starts_with("/mnt/expand/");
        if METHOD.is_match(symbol) {
            return Some((symbol.into(), java_app(symbol), false));
        }
        let key = if symbol.is_empty() {
            format!(
                "{name} pc {}",
                m[1].trim_start_matches('0').to_ascii_lowercase()
            )
        } else {
            format!("{name} {symbol}")
        };
        return Some((key, app, false));
    }
    if let Some(m) = JAVA.captures(line) {
        return Some((m[1].into(), java_app(&m[1]), false));
    }
    if let Some(m) = WIRE.captures(line) {
        return Some(image(&m[3], &m[2], resolved));
    }
    if let Some(m) = IMAGE.captures(line) {
        return Some(image(&m[1], &m[2], resolved));
    }
    let m = RESOLVED.captures(line)?;
    Some((
        m[1].trim().into(),
        !matches!(m[2].trim(), "" | "<unknown>" | "<compiler-generated>"),
        false,
    ))
}
pub(super) fn fingerprint(stack: &str) -> Option<String> {
    let mut lines = stack.lines();
    let first = lines.next()?;
    let kind = first.split(':').next()?.trim();
    if !matches!(
        kind,
        "NativeCrash" | "ApplicationNotResponding" | "AppHang" | "WatchdogTermination"
    ) {
        return None;
    }
    let resolved = lines.clone().any(|l| {
        RESOLVED.is_match(l) && !NATIVE.is_match(l) && !WIRE.is_match(l) && !IMAGE.is_match(l)
    });
    let mut top = Vec::new();
    let mut app = Vec::new();
    for (key, in_app, image_only) in lines.filter_map(|l| frame(l, resolved)) {
        if image_only && top.last() == Some(&key) {
            continue;
        }
        if top.len() < 5 {
            top.push(key.clone())
        }
        if in_app {
            app.push(key);
            if app.len() == 5 {
                break;
            }
        }
    }
    let frames = if !app.is_empty() {
        app.join("\n")
    } else if !top.is_empty() {
        top.join("\n")
    } else {
        NUMBER
            .replace_all(&HEX.replace_all(first, "<hex>"), "<n>")
            .split_whitespace()
            .collect::<Vec<_>>()
            .join(" ")
    };
    Some(format!("{kind}\n{frames}"))
}
const JAVA_SYSTEM: &[&str] = &[
    "java.",
    "javax.",
    "jakarta.",
    "jdk.",
    "sun.",
    "com.sun.",
    "kotlin.",
    "kotlinx.",
    "android.",
    "androidx.",
    "com.android.",
    "com.google.android.",
    "dalvik.",
    "libcore.",
    "org.json.",
];
const IOS_SYSTEM: &[&str] = &[
    "CoreFoundation",
    "Foundation",
    "CFNetwork",
    "Security",
    "UIKitCore",
    "UIKit",
    "SwiftUI",
    "GraphicsServices",
    "QuartzCore",
    "CoreGraphics",
    "CoreText",
    "CoreData",
    "CoreImage",
    "CoreAudio",
    "CoreVideo",
    "CoreServices",
    "CoreMotion",
    "CoreLocation",
    "Metal",
    "MetalKit",
    "ImageIO",
    "Combine",
    "Network",
    "AudioToolbox",
    "AVFoundation",
    "WebKit",
    "JavaScriptCore",
    "dyld",
    "FrontBoardServices",
    "BaseBoard",
    "RunningBoardServices",
    "UIKitServices",
    "SwiftUICore",
    "AttributeGraph",
];

#[cfg(test)]
mod ascii_tests {
    use super::*;

    #[test]
    fn whitespace_is_ascii_like_go() {
        assert!(JAVA.is_match("\tat com.app.Main.run(Main.kt:3)"));
        assert!(!JAVA.is_match("\u{2003}at com.app.Main.run(Main.kt:3)"));
        assert!(!NATIVE.is_match("#00\u{a0}pc 0001 libapp.so"));
        assert!(!IMAGE.is_match("#0\u{2003}App+0x10"));
        assert!(IMAGE.is_match("#0 \u{2003}App+0x10"));
    }
}
