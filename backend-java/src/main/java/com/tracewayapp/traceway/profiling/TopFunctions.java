package com.tracewayapp.traceway.profiling;

import com.tracewayapp.traceway.queries.text.GoStrings;
import com.tracewayapp.traceway.telemetry.read.ProfileReads.StackValue;

import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/** The functions that count the most themselves. */
public final class TopFunctions {
    private static final Comparator<Function> LARGEST_FIRST = Comparator.comparingLong(Function::flat)
            .thenComparingLong(Function::cum).reversed().thenComparing(Function::name, GoStrings::compare);

    /**
     * @param flat what the function counts itself
     * @param cum the same with everything it calls
     */
    public record Function(String name, long flat, long cum, double flatPct, double cumPct) {}

    private TopFunctions() {}

    public static List<Function> of(List<StackValue> stacks, int limit) {
        Map<String, Long> flat = new HashMap<>();
        Map<String, Long> cumulative = new HashMap<>();
        long total = 0;
        for (StackValue stack : stacks) {
            total += stack.value();
            if (!stack.stack().isEmpty()) {
                flat.merge(stack.stack().getLast(), stack.value(), Long::sum);
            }
            // A recursive function is on the stack many times but counts once.
            new HashSet<>(stack.stack()).forEach(frame -> cumulative.merge(frame, stack.value(), Long::sum));
        }
        long all = total;
        return cumulative.entrySet().stream()
                .map(entry -> {
                    long self = flat.getOrDefault(entry.getKey(), 0L);
                    return new Function(entry.getKey(), self, entry.getValue(), percent(self, all), percent(entry.getValue(), all));
                })
                .sorted(LARGEST_FIRST).limit(limit).toList();
    }

    private static double percent(long part, long all) {
        return all > 0 ? (double) part / all * 100 : 0;
    }
}
