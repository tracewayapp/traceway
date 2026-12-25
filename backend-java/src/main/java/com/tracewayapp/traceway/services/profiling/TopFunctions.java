package com.tracewayapp.traceway.services.profiling;

import com.tracewayapp.traceway.dto.telemetry.ProfileFunctionResponse;
import com.tracewayapp.traceway.query.text.ByteText;
import com.tracewayapp.traceway.repositories.telemetry.ProfileReads.StackValue;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/** The functions that count the most themselves. */
final class TopFunctions {
    private static final Comparator<ProfileFunctionResponse> LARGEST_FIRST =
            Comparator.comparingLong(ProfileFunctionResponse::flat).thenComparingLong(ProfileFunctionResponse::cum).reversed()
                    .thenComparing(ProfileFunctionResponse::name, ByteText::compare);

    private TopFunctions() {}

    static List<ProfileFunctionResponse> of(List<StackValue> stacks, int limit) {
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
                    return new ProfileFunctionResponse(entry.getKey(), self, entry.getValue(), percent(self, all),
                            percent(entry.getValue(), all));
                })
                .sorted(LARGEST_FIRST).limit(limit).toList();
    }

    private static double percent(long part, long all) {
        return all > 0 ? (double) part / all * 100 : 0;
    }
}
