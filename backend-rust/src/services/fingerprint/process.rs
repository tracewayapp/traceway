//! Reports an app's operating system makes about a process: crashes of native code, hangs and
//! watchdog kills. The frames below the app's own differ between two occurrences of one problem,
//! so these are grouped by their top in-app frames.

use std::sync::LazyLock;

use regex::Regex;

/// How many frames tell one problem from another.
const FRAMES: usize = 5;

macro_rules! pattern {
    ($name:ident, $pattern:literal) => {
        static $name: LazyLock<Regex> = LazyLock::new(|| Regex::new($pattern).unwrap());
    };
}
// `#00 pc 0001234 /data/app/lib/libapp.so (symbol+0x12) (BuildId: ..)`
pattern!(
    NATIVE,
    r"^[\t\n\f\r ]*(?:native:[\t\n\f\r ]*)?#[0-9]+[\t\n\f\r ]+pc[\t\n\f\r ]+([0-9a-fA-F]+)[\t\n\f\r ]+(.+?)[\t\n\f\r ]*$"
);
// `at com.app.Main.run(Main.kt:3)`
pattern!(
    JAVA,
    r"^[\t\n\f\r ]*at[\t\n\f\r ]+([a-zA-Z0-9_$.<>-]+)\([^)]*\)[\t\n\f\r ]*$"
);
// `#0 <image UUID> 0x1234 App`, as the iOS SDK sends it.
pattern!(
    WIRE,
    r"^[\t\n\f\r ]*#[0-9]+[\t\n\f\r ]+([0-9a-fA-F]{8}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{12})[\t\n\f\r ]+0x([0-9a-fA-F]+)[\t\n\f\r ]*(.*)$"
);
// `#0 Checkout.pay() (Checkout.swift:12)`, a symbolicated `WIRE`.
pattern!(
    RESOLVED,
    r"^[\t\n\f\r ]*#[0-9]+[\t\n\f\r ]+(.+?)[\t\n\f\r ]+\((.+)\)[\t\n\f\r ]*$"
);
// `#0 App+0x1234`, one without symbols.
pattern!(
    IMAGE,
    r"^[\t\n\f\r ]*#[0-9]+[\t\n\f\r ]+([^\t\n\f\r ].*?)\+0x([0-9a-fA-F]+)[\t\n\f\r ]*$"
);
pattern!(OFFSET, r"\+(?:0x[0-9a-fA-F]+|[0-9]+)$");
pattern!(METHOD, r"^[a-zA-Z0-9_$]+(?:\.[a-zA-Z0-9_$<>-]+)+$");
pattern!(HEX, r"0x[0-9a-fA-F]+");
pattern!(NUMBER, r"[0-9]+");

/// Prefixes of the classes that are not an app's own.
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

/// Images that are not an app's own.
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

struct Frame {
    /// What names it, whatever the install and the address space.
    key: String,
    in_app: bool,
    /// Whether only its image is known, not where in it.
    image_only: bool,
}

/// What an operating system's report is grouped by, or `None` for any other exception.
pub fn fingerprint(stack: &str) -> Option<String> {
    let mut lines = stack.lines();
    let first = lines.next()?;
    let kind = first.split(':').next()?.trim();
    if !matches!(
        kind,
        "NativeCrash" | "ApplicationNotResponding" | "AppHang" | "WatchdogTermination"
    ) {
        return None;
    }
    let is_resolved = |line| {
        RESOLVED.is_match(line)
            && ![&*NATIVE, &WIRE, &IMAGE]
                .into_iter()
                .any(|other| other.is_match(line))
    };
    let resolved = lines.clone().any(is_resolved);
    let mut top: Vec<String> = vec![];
    let mut app = vec![];
    for frame in lines.filter_map(|line| Frame::read(line, resolved)) {
        if frame.image_only && top.last() == Some(&frame.key) {
            continue;
        }
        if top.len() < FRAMES {
            top.push(frame.key.clone());
        }
        if frame.in_app {
            app.push(frame.key);
            if app.len() == FRAMES {
                break;
            }
        }
    }
    let frames = if !app.is_empty() {
        app.join("\n")
    } else if !top.is_empty() {
        top.join("\n")
    } else {
        let line = HEX.replace_all(first, "<hex>");
        let line = NUMBER.replace_all(&line, "<n>");
        line.split_whitespace().collect::<Vec<_>>().join(" ")
    };
    Some(format!("{kind}\n{frames}"))
}

impl Frame {
    /// `resolved` says whether any frame of the stack has symbols: the others are then not the
    /// app's.
    fn read(line: &str, resolved: bool) -> Option<Self> {
        if let Some(parts) = NATIVE.captures(line) {
            Some(Self::native(&parts[1], &parts[2]))
        } else if let Some(parts) = JAVA.captures(line) {
            Some(Self::java(&parts[1]))
        } else if let Some(parts) = WIRE.captures(line) {
            Some(Self::image(&parts[3], &parts[2], resolved))
        } else if let Some(parts) = IMAGE.captures(line) {
            Some(Self::image(&parts[1], &parts[2], resolved))
        } else {
            RESOLVED.captures(line).map(|parts| Self {
                key: parts[1].trim().into(),
                in_app: !matches!(parts[2].trim(), "" | "<unknown>" | "<compiler-generated>"),
                image_only: false,
            })
        }
    }

    fn native(address: &str, place: &str) -> Self {
        let (path, symbol) = split_place(place);
        if METHOD.is_match(symbol) {
            return Self::java(symbol);
        }
        let file = path.rsplit(['/', '!']).next();
        let name = file
            .filter(|name| !name.is_empty() && !path.starts_with('['))
            .unwrap_or(path);
        Self {
            key: if symbol.is_empty() {
                format!("{name} pc {}", shortened(address))
            } else {
                format!("{name} {symbol}")
            },
            in_app: path.starts_with("/data/") || path.starts_with("/mnt/expand/"),
            image_only: false,
        }
    }

    fn java(name: &str) -> Self {
        Self {
            key: name.into(),
            in_app: !JAVA_SYSTEM.iter().any(|prefix| name.starts_with(prefix)),
            image_only: false,
        }
    }

    fn image(name: &str, offset: &str, resolved: bool) -> Self {
        let name = name.trim();
        let unknown = name.is_empty() || name == "<unknown>";
        let system = IOS_SYSTEM.contains(&name)
            || name.starts_with("libswift")
            || (name.starts_with("lib") && name.ends_with(".dylib"));
        if unknown || system || resolved {
            return Self {
                key: if unknown { "<unknown>" } else { name }.into(),
                in_app: false,
                image_only: true,
            };
        }
        Self {
            key: format!("{name}+0x{}", shortened(offset)),
            in_app: true,
            image_only: false,
        }
    }
}

/// An address in one spelling.
fn shortened(address: &str) -> String {
    address.trim_start_matches('0').to_ascii_lowercase()
}

/// Splits the place of a native frame into its file and its symbol, which may be empty. Groups in
/// parentheses follow the file: the symbol and notes on the build.
fn split_place(mut rest: &str) -> (&str, &str) {
    let mut symbol = "";
    while rest.ends_with(')') {
        let mut depth = 0;
        let opening = rest.char_indices().rev().find(|(_, letter)| {
            match letter {
                ')' => depth += 1,
                '(' => depth -= 1,
                _ => {}
            }
            depth == 0
        });
        let Some((at, _)) = opening.filter(|(at, _)| *at > 0) else {
            break;
        };
        let group = rest[at + 1..rest.len() - 1].trim();
        let is_note =
            group.starts_with("BuildId:") || group.starts_with("offset 0x") || group == "deleted";
        if !is_note {
            if !symbol.is_empty() {
                break;
            }
            symbol = OFFSET
                .find(group)
                .map_or(group, |offset| &group[..offset.start()]);
        }
        rest = rest[..at].trim();
    }
    (rest, symbol)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn whitespace_is_ascii() {
        assert!(JAVA.is_match("\tat com.app.Main.run(Main.kt:3)"));
        assert!(!JAVA.is_match("\u{2003}at com.app.Main.run(Main.kt:3)"));
        assert!(!NATIVE.is_match("#00\u{a0}pc 0001 libapp.so"));
        assert!(!IMAGE.is_match("#0\u{2003}App+0x10"));
        assert!(IMAGE.is_match("#0 \u{2003}App+0x10"));
    }

    #[test]
    fn a_crash_is_grouped_by_the_frames_of_the_app() {
        let stack = "NativeCrash: SIGSEGV\n\
            #00 pc 000000000004e2a8  /apex/com.android.runtime/lib64/bionic/libc.so (abort+164) (BuildId: 01)\n\
            #01 pc 0000000000001A2b  /data/app/~~x/com.app/lib/arm64/libapp.so (pay(int)+12) (BuildId: 02)\n\
            #02 pc 0000000000001A2b  /data/app/~~x/com.app/lib/arm64/libapp.so\n\
            \tat com.app.Main.run(Main.kt:3)\n\
            \tat android.os.Looper.loop(Looper.java:1)";
        let expected = "NativeCrash\nlibapp.so pay(int)\nlibapp.so pc 1a2b\ncom.app.Main.run";
        assert_eq!(fingerprint(stack).unwrap(), expected);
        let hang = "AppHang: 2500 ms\n#0 UIKitCore+0x10\n#1 UIKitCore+0x20\n#2 App+0x00FF";
        assert_eq!(fingerprint(hang).unwrap(), "AppHang\nApp+0xff");
        let bare = "WatchdogTermination: killed after 20 s at 0xff";
        assert_eq!(
            fingerprint(bare).unwrap(),
            "WatchdogTermination\nWatchdogTermination: killed after <n> s at <hex>"
        );
        assert!(fingerprint("Error: x").is_none());
    }
}
