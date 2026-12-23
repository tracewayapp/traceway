package com.tracewayapp.traceway.symbolication.android;

import com.tracewayapp.traceway.symbolication.android.R8Mapping.Lines;
import com.tracewayapp.traceway.symbolication.android.R8Mapping.Member;
import com.tracewayapp.traceway.symbolication.flat.FlatReader;
import com.tracewayapp.traceway.symbolication.flat.FlatWriter;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * The artifact of an R8 mapping: classes sorted by their obfuscated name, each with its members sorted by theirs.
 *
 * <pre>
 * header   magic, version, class, member and string counts
 * classes  obfuscated name, original name, file, first member, member count
 * members  obfuscated name, original class, method, file, obfuscated lines, original lines, flags
 * strings
 * </pre>
 */
public final class R8Artifact {
    private static final String MAGIC = "TWR8";
    private static final int VERSION = 1;
    private static final int HEADER_BYTES = 20;
    private static final int CLASS_BYTES = 20;
    private static final int MEMBER_BYTES = 36;
    private static final int HAS_OBFUSCATED_LINES = 1;
    private static final int HAS_ORIGINAL_LINES = 2;
    private static final int SYNTHESIZED = 4;
    private static final Lines NO_LINES = new Lines(0, 0);

    private final FlatReader data;
    private final int classes;
    private final long membersOffset;
    private final long members;
    private final FlatReader.Strings strings;

    private R8Artifact(FlatReader data, int classes, long membersOffset, long members, FlatReader.Strings strings) {
        this.data = data;
        this.classes = classes;
        this.membersOffset = membersOffset;
        this.members = members;
        this.strings = strings;
    }

    // ---- writing --------------------------------------------------------------------------------------------

    public static byte[] build(byte[] mappingText) {
        R8Mapping mapping = R8Mapping.parse(new String(mappingText, StandardCharsets.UTF_8));
        FlatWriter.Strings strings = new FlatWriter.Strings();
        FlatWriter classRecords = new FlatWriter(1024);
        FlatWriter memberRecords = new FlatWriter(1024);
        int count = 0;
        for (Map.Entry<String, String> named : mapping.classes().entrySet()) {
            int first = count;
            Map<String, List<Member>> methods = new TreeMap<>(R8Mapping::compareBytes);
            methods.putAll(mapping.members(named.getKey()));
            for (Map.Entry<String, List<Member>> method : methods.entrySet()) {
                for (Member member : method.getValue()) {
                    memberRecords.int32(strings.intern(method.getKey()));
                    write(member, mapping, strings, memberRecords);
                    count++;
                }
            }
            classRecords.int32(strings.intern(named.getKey())).int32(strings.intern(named.getValue()))
                    .int32(strings.intern(mapping.sourceFile(named.getValue()))).int32(first).int32(count - first);
        }
        return new FlatWriter(1024).magic(MAGIC).int32(VERSION).int32(mapping.classes().size()).int32(count)
                .int32(strings.count()).bytes(classRecords.toByteArray()).bytes(memberRecords.toByteArray())
                .strings(strings).toByteArray();
    }

    private static void write(Member member, R8Mapping mapping, FlatWriter.Strings strings, FlatWriter out) {
        out.int32(strings.intern(member.className())).int32(strings.intern(member.method()))
                .int32(strings.intern(mapping.sourceFile(member.className())));
        for (Lines lines : new Lines[] {member.obfuscated(), member.original()}) {
            Lines written = lines == null ? NO_LINES : lines;
            out.int32((int) written.first()).int32((int) written.last());
        }
        out.int32((member.obfuscated() == null ? 0 : HAS_OBFUSCATED_LINES)
                | (member.original() == null ? 0 : HAS_ORIGINAL_LINES) | (member.synthesized() ? SYNTHESIZED : 0));
    }

    // ---- reading --------------------------------------------------------------------------------------------

    /** @return empty when the bytes are not an artifact of this version */
    static Optional<R8Artifact> open(ByteBuffer artifact) {
        FlatReader data = new FlatReader(artifact);
        if (!data.hasMagic(MAGIC, VERSION, HEADER_BYTES)) {
            return Optional.empty();
        }
        long classes = data.unsigned(8);
        long members = data.unsigned(12);
        long membersOffset = HEADER_BYTES + classes * CLASS_BYTES;
        return data.strings(membersOffset + members * MEMBER_BYTES, data.unsigned(16))
                .map(strings -> new R8Artifact(data, (int) classes, membersOffset, members, strings));
    }

    public static boolean isValid(ByteBuffer artifact) {
        return open(artifact).isPresent();
    }

    private String string(long record) {
        return strings.get(data.int32(record)).orElse("");
    }

    /** An obfuscated class. */
    record ClassName(String original, String file, long firstMember, long members) {}

    Optional<ClassName> find(String obfuscatedClass) {
        int found = FlatReader.firstWhere(classes, i -> R8Mapping.compareBytes(string(classRecord(i)), obfuscatedClass) >= 0);
        long record = classRecord(found);
        return found == classes || !string(record).equals(obfuscatedClass) ? Optional.empty()
                : Optional.of(new ClassName(string(record + 4), string(record + 8), data.unsigned(record + 12),
                        data.unsigned(record + 16)));
    }

    private static long classRecord(int i) {
        return HEADER_BYTES + (long) i * CLASS_BYTES;
    }

    /** A place in the source. */
    record Original(String function, String file, long line) {}

    /** What an obfuscated line comes from: the method and the ones inlined into it, innermost first. */
    List<Original> originals(ClassName owner, String obfuscatedMethod, long line) {
        if (owner.firstMember + owner.members > members) {
            return List.of();
        }
        long start = membersOffset + owner.firstMember * MEMBER_BYTES;
        int first = FlatReader.firstWhere((int) owner.members,
                i -> R8Mapping.compareBytes(string(start + (long) i * MEMBER_BYTES), obfuscatedMethod) >= 0);
        List<Original> originals = new ArrayList<>();
        for (long i = first; i < owner.members; i++) {
            long record = start + i * MEMBER_BYTES;
            if (!string(record).equals(obfuscatedMethod)) {
                break;
            }
            int flags = data.int32(record + 32);
            boolean covers = (flags & HAS_OBFUSCATED_LINES) == 0
                    || line >= data.int32(record + 16) && line <= data.int32(record + 20);
            if (covers && (flags & SYNTHESIZED) == 0) {
                originals.add(new Original(string(record + 4) + "." + string(record + 8), string(record + 12),
                        originalLine(record, flags, line)));
            }
        }
        return originals;
    }

    private long originalLine(long record, int flags, long line) {
        if ((flags & HAS_ORIGINAL_LINES) == 0) {
            return line;
        }
        int first = data.int32(record + 16);
        int originalFirst = data.int32(record + 24);
        boolean oneToOne = (flags & HAS_OBFUSCATED_LINES) != 0 && data.int32(record + 20) > first
                && data.int32(record + 28) > originalFirst;
        return oneToOne ? originalFirst + (line - first) : originalFirst;
    }
}
