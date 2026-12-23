package com.tracewayapp.traceway.ingest.hash;

import com.tracewayapp.traceway.util.GoStrings;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Groups the issues the app SDKs read from what the OS recorded about a process: tombstones and MetricKit crashes,
 * ANRs, main-thread hangs and watchdog kills. The frames below the app's own, install paths, build ids and program
 * counters in system libraries change between two occurrences of one problem, so these issues group by their type and
 * their top in-app frames.
 */
final class AppIssueFingerprint {
    private static final Set<String> TYPES = Set.of("NativeCrash", "ApplicationNotResponding", "AppHang", "WatchdogTermination");
    /** Enough to tell two call sites apart, few enough that a hang sampled one call deeper stays in its group. */
    private static final int MAX_FRAMES = 5;

    private static final String WS = "[\\t\\n\\f\\r ]";
    /** {@code #00 pc 000000000004f8c8  /apex/.../libc.so (abort+164) (BuildId: ...)}, in an ANR dump after {@code native:}. */
    private static final Pattern NATIVE_FRAME = Pattern.compile(
            "(?d)^" + WS + "*(?:native:" + WS + "*)?#\\d+" + WS + "+pc" + WS + "+([0-9a-fA-F]+)" + WS + "+([^\\t\\n\\f\\r ].*|"
                    + WS + ")\\z");
    private static final Pattern JAVA_FRAME = Pattern.compile(
            "^" + WS + "*at" + WS + "+([\\w$.<>-]+)\\(([^)]*)\\)" + WS + "*\\z");
    /** The iOS SDK's frame before symbolication: {@code #00 <image uuid> 0x<offset in image> <image>}. */
    private static final Pattern IOS_WIRE_FRAME = Pattern.compile("(?d)^" + WS + "*#\\d+" + WS
            + "+([0-9a-fA-F]{8}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{12})" + WS
            + "+0x([0-9a-fA-F]+)" + WS + "*(.*)\\z");
    /** {@code #3  ViewController.load() (ViewController.swift:42)} or {@code #4  UIKitCore+0x1f2c}. */
    private static final Pattern IOS_FRAME = Pattern.compile("(?d)^" + WS + "*#\\d+" + WS + "+([^\\t\\n\\f\\r ].*)\\z");
    private static final Pattern HEX_DIGITS = Pattern.compile("[0-9a-fA-F]+");
    private static final Pattern SYMBOL_OFFSET = Pattern.compile("\\+(?:0x[0-9a-fA-F]+|\\d+)\\z");
    private static final Pattern JAVA_METHOD = Pattern.compile("^[\\w$]+(?:\\.[\\w$<>-]+)+\\z");
    private static final Pattern DIGITS = Pattern.compile("\\d+");

    private static final List<String> JAVA_SYSTEM_PREFIXES = List.of("java.", "javax.", "jakarta.", "jdk.", "sun.", "com.sun.",
            "kotlin.", "kotlinx.", "android.", "androidx.", "com.android.", "com.google.android.", "dalvik.", "libcore.",
            "org.json.");
    /** Apple's images as far as a name tells: all there is to go by when no dSYM resolved a frame of the trace. */
    private static final Set<String> IOS_SYSTEM_IMAGES = Set.of("CoreFoundation", "Foundation", "CFNetwork", "Security",
            "UIKitCore", "UIKit", "SwiftUI", "GraphicsServices", "QuartzCore", "CoreGraphics", "CoreText", "CoreData",
            "CoreImage", "CoreAudio", "CoreVideo", "CoreServices", "CoreMotion", "CoreLocation", "Metal", "MetalKit", "ImageIO",
            "Combine", "Network", "AudioToolbox", "AVFoundation", "WebKit", "JavaScriptCore", "dyld", "FrontBoardServices",
            "BaseBoard", "RunningBoardServices", "UIKitServices", "SwiftUICore", "AttributeGraph");

    private AppIssueFingerprint() {}

    /**
     * What one frame line says that is the same on every device running the same code.
     *
     * @param inApp whether the frame is the app's own
     * @param imageOnly whether all it names is the image it is in
     */
    private record Frame(String key, boolean inApp, boolean imageOnly) {}

    private record IosFrame(String name, String location, String offset) {
        boolean resolved() {
            return offset == null;
        }
    }

    private record NativeLocation(String path, String symbol) {}

    /** The type of a trace that groups by frames, or null. */
    static String issueType(String stackTrace) {
        int lineEnd = stackTrace.indexOf('\n');
        String first = lineEnd < 0 ? stackTrace : stackTrace.substring(0, lineEnd);
        int colon = first.indexOf(':');
        String type = GoStrings.trimSpace(colon < 0 ? first : first.substring(0, colon));
        return TYPES.contains(type) ? type : null;
    }

    static String of(String type, String stackTrace) {
        List<String> lines = List.of(stackTrace.replace("\r\n", "\n").split("\n", -1));
        List<String> frames = lines.subList(1, lines.size());
        boolean symbolicated = frames.stream().anyMatch(AppIssueFingerprint::isResolvedByDsym);
        List<String> inApp = new ArrayList<>();
        List<String> top = new ArrayList<>();
        for (String line : frames) {
            Frame frame = parse(line, symbolicated);
            // An image's name says no more the second time: a sample one call deeper in a system framework is the same run.
            if (frame == null || (frame.imageOnly() && !top.isEmpty() && top.getLast().equals(frame.key()))) {
                continue;
            }
            if (top.size() < MAX_FRAMES) {
                top.add(frame.key());
            }
            if (frame.inApp() && inApp.size() < MAX_FRAMES) {
                inApp.add(frame.key());
            }
        }
        if (top.isEmpty()) {
            return type + "\n" + withoutNumbers(lines.getFirst());
        }
        return type + "\n" + String.join("\n", inApp.isEmpty() ? top : inApp);
    }

    private static String withoutNumbers(String message) {
        String text = DIGITS.matcher(ExceptionHash.hideHex(message)).replaceAll("<n>");
        StringBuilder out = new StringBuilder(text.length());
        boolean gap = false;
        for (char c : GoStrings.trimSpace(text).toCharArray()) {
            if (GoStrings.isSpace(c)) {
                gap = true;
                continue;
            }
            if (gap) {
                out.append(' ');
                gap = false;
            }
            out.append(c);
        }
        return out.toString();
    }

    private static Frame parse(String line, boolean symbolicated) {
        Matcher nativeFrame = NATIVE_FRAME.matcher(line);
        if (nativeFrame.find()) {
            return nativeFrame(nativeFrame.group(1), nativeFrame.group(2));
        }
        Matcher java = JAVA_FRAME.matcher(line);
        if (java.find()) {
            return new Frame(java.group(1), !isJavaSystemClass(java.group(1)), false);
        }
        Matcher wire = IOS_WIRE_FRAME.matcher(line);
        if (wire.find()) {
            return imageFrame(wire.group(3), wire.group(2), symbolicated);
        }
        IosFrame ios = iosFrame(line);
        if (ios == null) {
            return null;
        }
        if (!ios.resolved()) {
            return imageFrame(ios.name(), ios.offset(), symbolicated);
        }
        String location = GoStrings.trimSpace(ios.location());
        boolean system = location.isEmpty() || location.equals("<compiler-generated>") || location.equals("<unknown>");
        return new Frame(GoStrings.trimSpace(ios.name()), !system, false);
    }

    private static Frame nativeFrame(String programCounter, String rest) {
        NativeLocation location = splitNative(rest);
        String library = libraryName(location.path());
        boolean inApp = location.path().startsWith("/data/") || location.path().startsWith("/mnt/expand/");
        String symbol = location.symbol();
        if (symbol.isEmpty()) {
            // Without a symbol the program counter is all that tells two frames apart. It moves with every build of the
            // library, which for the app's own libraries is a new release, as a line number is for Java frames.
            return new Frame(library + " pc " + withoutLeadingZeros(programCounter), inApp, false);
        }
        if (JAVA_METHOD.matcher(symbol).find()) {
            // Compiled Java code names its method; the class says whose it is.
            return new Frame(symbol, !isJavaSystemClass(symbol), false);
        }
        return new Frame(library + " " + symbol, inApp, false);
    }

    /**
     * An offset is the same wherever one build of the app runs only inside the app's own binaries: a system image moves
     * with every OS build, so there the image alone is the key. dSYMs resolve the app's frames and no others, so in a
     * trace with a resolved frame everything left as an offset is outside the app.
     */
    private static Frame imageFrame(String rawImage, String offset, boolean symbolicated) {
        String image = GoStrings.trimSpace(rawImage);
        if (image.isEmpty() || image.equals("<unknown>")) {
            return new Frame("<unknown>", false, true);
        }
        if (symbolicated || isIosSystemImage(image)) {
            return new Frame(image, false, true);
        }
        return new Frame(image + "+0x" + withoutLeadingZeros(offset), true, false);
    }

    private static boolean isResolvedByDsym(String line) {
        if (NATIVE_FRAME.matcher(line).find() || IOS_WIRE_FRAME.matcher(line).find()) {
            return false;
        }
        IosFrame frame = iosFrame(line);
        return frame != null && frame.resolved();
    }

    private static IosFrame iosFrame(String line) {
        Matcher matcher = IOS_FRAME.matcher(line);
        if (!matcher.find()) {
            return null;
        }
        String text = trimRegexSpace(matcher.group(1));
        int offset = text.lastIndexOf("+0x");
        if (offset > 0 && HEX_DIGITS.matcher(text.substring(offset + 3)).matches()) {
            return new IosFrame(text.substring(0, offset), null, text.substring(offset + 3));
        }
        if (!text.endsWith(")")) {
            return null;
        }
        for (int open = text.indexOf('(', 2); open >= 0; open = text.indexOf('(', open + 1)) {
            if (isRegexSpace(text.charAt(open - 1))) {
                return open + 2 < text.length()
                        ? new IosFrame(text.substring(0, open - 1), text.substring(open + 1, text.length() - 1), null) : null;
            }
        }
        return null;
    }

    private static String trimRegexSpace(String text) {
        int end = text.length();
        while (end > 0 && isRegexSpace(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, end);
    }

    private static boolean isRegexSpace(char c) {
        return c == ' ' || (c >= '\t' && c <= '\r' && c != 0x0B);
    }

    /**
     * Separates the mapped file from the symbol, reading the parenthesised groups the unwinder appends from the end:
     * {@code (BuildId: ...)}, {@code (symbol+offset)}, {@code (offset 0x...)}, and a file's own {@code (deleted)}. A symbol
     * may hold parentheses itself.
     */
    private static NativeLocation splitNative(String text) {
        String rest = GoStrings.trimSpace(text);
        String symbol = "";
        while (rest.endsWith(")")) {
            int open = matchingParenthesis(rest);
            if (open <= 0) {
                break;
            }
            String group = GoStrings.trimSpace(rest.substring(open + 1, rest.length() - 1));
            if (!group.startsWith("BuildId:") && !group.startsWith("offset 0x") && !group.equals("deleted")) {
                if (!symbol.isEmpty()) {
                    break;
                }
                symbol = SYMBOL_OFFSET.matcher(group).replaceAll("");
            }
            rest = GoStrings.trimSpace(rest.substring(0, open));
        }
        return new NativeLocation(rest, symbol);
    }

    private static int matchingParenthesis(String text) {
        int depth = 0;
        for (int i = text.length() - 1; i >= 0; i--) {
            char c = text.charAt(i);
            if (c == ')') {
                depth++;
            } else if (c == '(' && --depth == 0) {
                return i;
            }
        }
        return -1;
    }

    /** The directory an app is installed in is random per install, and a library in the APK reads {@code base.apk!libfoo.so}. */
    private static String libraryName(String path) {
        int cut = Math.max(path.lastIndexOf('/'), path.lastIndexOf('!'));
        return cut >= 0 && cut + 1 < path.length() && !path.startsWith("[") ? path.substring(cut + 1) : path;
    }

    private static String withoutLeadingZeros(String hex) {
        int start = 0;
        while (start < hex.length() && hex.charAt(start) == '0') {
            start++;
        }
        return hex.substring(start).toLowerCase(Locale.ROOT);
    }

    private static boolean isJavaSystemClass(String name) {
        return JAVA_SYSTEM_PREFIXES.stream().anyMatch(name::startsWith);
    }

    private static boolean isIosSystemImage(String image) {
        return IOS_SYSTEM_IMAGES.contains(image) || image.startsWith("libswift")
                || (image.startsWith("lib") && image.endsWith(".dylib"));
    }
}
