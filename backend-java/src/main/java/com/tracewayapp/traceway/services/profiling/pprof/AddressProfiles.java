package com.tracewayapp.traceway.services.profiling.pprof;

import com.google.re2j.Matcher;
import com.google.re2j.Pattern;
import com.tracewayapp.traceway.services.profiling.pprof.PprofException.UnrecognizedException;
import com.tracewayapp.traceway.util.IntegerText;
import com.tracewayapp.traceway.util.Strings;

/**
 * The text profiles of gperftools and of Go's {@code debug=1} handlers. Their stacks are bare addresses, so an upload that
 * reads well is accepted with nothing to store; one that does not is refused with what is wrong with it.
 */
final class AddressProfiles {
    private static final Pattern GO_COUNT_HEADER = Pattern.compile("\\A(\\S+) profile: total \\d+\\z");
    private static final Pattern GO_COUNT = Pattern.compile("\\A(\\d+) @(( 0x[0-9a-f]+)+)\\z");
    private static final Pattern HEAP_HEADER =
            Pattern.compile("heap profile: *(\\d+): *(\\d+) *\\[ *(\\d+): *(\\d+) *\\] *@ *(heap[_a-z0-9]*)/?(\\d*)");
    private static final Pattern GROWTH_HEADER =
            Pattern.compile("heap profile: *(\\d+): *(\\d+) *\\[ *(\\d+): *(\\d+) *\\] @ (growth|fragmentation)z?");
    private static final Pattern HEAP_SAMPLE = Pattern.compile("(-?\\d+): *(-?\\d+) *\\[ *(\\d+): *(\\d+) *] @([ x0-9a-f]*)");
    private static final Pattern THREADZ_START = Pattern.compile("--- threadz \\d+ ---");
    private static final Pattern THREAD_START =
            Pattern.compile("--- Thread ([[:xdigit:]]+) \\(name: (.*)/(\\d+)\\) stack: ---");
    private static final Pattern CONTENTION_SAMPLE = Pattern.compile("(\\d+) *(\\d+) @([ x0-9a-f]*)");

    private AddressProfiles() {}

    static PprofProfile readGoCount(byte[] data) throws PprofException {
        Scanner lines = new Scanner(data);
        skipComments(lines);
        if (!GO_COUNT_HEADER.matcher(lines.line()).find()) {
            throw new UnrecognizedException();
        }
        while (lines.next()) {
            String line = lines.line();
            if (isComment(line)) {
                continue;
            }
            if (line.startsWith("---")) {
                break;
            }
            Matcher sample = GO_COUNT.matcher(line);
            if (!sample.find()) {
                throw new PprofException("malformed profile format");
            }
            try {
                IntegerText.parse(sample.group(1), 0);
                AddressSample.addresses(sample.group(2));
            } catch (IntegerText.NumberException | PprofException e) {
                throw new PprofException("malformed profile format", e);
            }
        }
        lines.skipRest();
        return PprofProfile.WITHOUT_FUNCTIONS;
    }

    static PprofProfile readHeap(byte[] data) throws PprofException {
        Scanner lines = new Scanner(data);
        if (!lines.next()) {
            throw new UnrecognizedException();
        }
        boolean allocations = readHeapHeader(lines.line());
        while (lines.next()) {
            String line = Strings.trimSpace(lines.line());
            if (isComment(line)) {
                continue;
            }
            if (isMemoryMap(line)) {
                break;
            }
            checkHeapSample(line, allocations);
        }
        lines.skipRest();
        return PprofProfile.WITHOUT_FUNCTIONS;
    }

    /** Whether the samples count allocations next to what is in use. */
    private static boolean readHeapHeader(String line) throws PprofException {
        Matcher header = HEAP_HEADER.matcher(line);
        if (!header.find()) {
            if (GROWTH_HEADER.matcher(line).find()) {
                return false;
            }
            throw new UnrecognizedException();
        }
        if (!header.group(6).isEmpty()) {
            try {
                IntegerText.parse(header.group(6), 10);
            } catch (IntegerText.NumberException e) {
                throw new UnrecognizedException();
            }
        }
        switch (header.group(5)) {
            case "heapz_v2", "heap_v2", "heapprofile", "heap" -> {
                return differsFromInUse(header.group(3), header.group(1)) || differsFromInUse(header.group(4), header.group(2));
            }
            default -> throw new UnrecognizedException();
        }
    }

    private static boolean differsFromInUse(String allocated, String inUse) {
        return !allocated.equals(inUse) && !allocated.equals("0");
    }

    private static void checkHeapSample(String line, boolean allocations) throws PprofException {
        Matcher sample = HEAP_SAMPLE.matcher(line);
        if (!sample.find()) {
            throw new PprofException("unexpected number of sample values: got 0, want 6");
        }
        try {
            if (allocations) {
                checkHeapCount(sample.group(3), sample.group(4), "allocation");
            }
            checkHeapCount(sample.group(1), sample.group(2), "inuse");
        } catch (IntegerText.NumberException e) {
            throw malformed(line, e);
        }
        checkAddresses(line, sample.group(5));
    }

    private static void checkHeapCount(String count, String size, String label)
            throws PprofException, IntegerText.NumberException {
        long objects = IntegerText.parse(count, 10);
        long bytes = IntegerText.parse(size, 10);
        if (objects == 0 && bytes != 0) {
            throw new PprofException(label + " count was 0 but " + label + " bytes was " + bytes);
        }
    }

    static PprofProfile readThreads(byte[] data) throws PprofException {
        Scanner lines = new Scanner(data);
        skipComments(lines);
        String line = lines.line();
        if (THREADZ_START.matcher(line).find()) {
            line = firstThread(lines);
        }
        while (!isMemoryMap(line) && !line.startsWith("---- no stack trace for")) {
            if (!THREAD_START.matcher(line).find()) {
                throw new UnrecognizedException();
            }
            line = skipThread(lines);
        }
        lines.skipRest();
        return PprofProfile.WITHOUT_FUNCTIONS;
    }

    private static String firstThread(Scanner lines) throws PprofException {
        try {
            while (lines.next()) {
                String line = lines.line();
                if (isMemoryMap(line) || line.startsWith("-")) {
                    return line;
                }
            }
        } catch (PprofException e) {
            // google/pprof does not say why this section cannot be read.
        }
        throw new UnrecognizedException();
    }

    /** Reads one thread's stack and returns the line after it, or its last line when nothing follows. */
    private static String skipThread(Scanner lines) throws PprofException {
        String line = "";
        while (lines.next()) {
            line = Strings.trimSpace(lines.line());
            if (line.startsWith("---")) {
                break;
            }
            if (!line.isEmpty() && !line.contains("same as previous thread")) {
                checkAddresses(line, line);
            }
        }
        return line;
    }

    static PprofProfile readContention(byte[] data) throws PprofException {
        Scanner lines = new Scanner(data);
        lines.next();
        String header = lines.line();
        if (!header.startsWith("--- contentionz ") && !header.startsWith("--- mutex:") && !header.startsWith("--- contention:")) {
            throw new UnrecognizedException();
        }
        readContentionSettings(lines);
        do {
            String line = Strings.trimSpace(lines.line());
            if (line.startsWith("---")) {
                break;
            }
            if (!isComment(line)) {
                checkContentionSample(line);
            }
        } while (lines.next());
        lines.skipRest();
        return PprofProfile.WITHOUT_FUNCTIONS;
    }

    /** Leaves the scanner on the first line that is no setting. */
    private static void readContentionSettings(Scanner lines) throws PprofException {
        while (lines.next()) {
            String line = Strings.trimSpace(lines.line());
            if (isComment(line)) {
                continue;
            }
            int equals = line.indexOf('=');
            if (line.startsWith("---") || equals < 0) {
                return;
            }
            String value = Strings.trimSpace(line.substring(equals + 1));
            switch (Strings.trimSpace(line.substring(0, equals))) {
                case "cycles/second", "sampling period", "ms since reset" -> {
                    try {
                        IntegerText.parse(value, 0);
                    } catch (IntegerText.NumberException e) {
                        throw new UnrecognizedException();
                    }
                }
                case "discarded samples" -> {
                }
                default -> throw new UnrecognizedException();
            }
        }
    }

    private static void checkContentionSample(String line) throws PprofException {
        Matcher sample = CONTENTION_SAMPLE.matcher(line);
        if (!sample.find()) {
            throw new UnrecognizedException();
        }
        try {
            IntegerText.parse(sample.group(1), 10);
            IntegerText.parse(sample.group(2), 10);
        } catch (IntegerText.NumberException e) {
            throw malformed(line, e);
        }
        checkAddresses(line, sample.group(3));
    }

    private static void checkAddresses(String line, String addresses) throws PprofException {
        try {
            AddressSample.addresses(addresses);
        } catch (PprofException e) {
            throw malformed(line, e);
        }
    }

    static PprofException malformed(String line, Exception cause) {
        return new PprofException("malformed sample: " + line + ": " + cause.getMessage(), cause);
    }

    /** Stops on the first line that says something. */
    private static void skipComments(Scanner lines) throws PprofException {
        while (lines.next() && isComment(lines.line())) {
            // Skipped.
        }
    }

    private static boolean isComment(String line) {
        String text = Strings.trimSpace(line);
        return text.isEmpty() || text.startsWith("#");
    }

    private static boolean isMemoryMap(String line) {
        return line.contains("--- Memory map: ---") || line.contains("MAPPED_LIBRARIES:");
    }
}
