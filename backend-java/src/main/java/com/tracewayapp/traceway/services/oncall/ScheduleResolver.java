package com.tracewayapp.traceway.services.oncall;

import com.tracewayapp.traceway.models.oncall.Layer;
import com.tracewayapp.traceway.models.oncall.OncallOverride;
import com.tracewayapp.traceway.models.oncall.Restriction;
import com.tracewayapp.traceway.models.oncall.ScheduleDefinition;
import com.tracewayapp.traceway.models.oncall.Shift;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * Who is on call when. Period boundaries are calendar times in the schedule's timezone, so a handoff at 09:00 stays at
 * 09:00 across daylight saving changes and those days are 23 or 25 hours long.
 */
public final class ScheduleResolver {
    /** How far ahead {@link #currentAndNext} looks. */
    static final Duration LOOKAHEAD = Duration.ofDays(35);

    private ScheduleResolver() {}

    private record Span(Instant start, Instant end) {}

    /** The person on call now and the next change, null without one. */
    public record CurrentAndNext(Shift current, Shift next) {}

    /** One layer's coverage of {@code [from, to)}, without stacking or overrides. */
    public static List<Shift> layer(Layer layer, ZoneId zone, Instant from, Instant to) {
        if (layer.userIds() == null || layer.userIds().isEmpty() || !from.isBefore(to)) {
            return List.of();
        }
        List<Shift> shifts = periods(layer, zone, from, to);
        if (layer.restrictions() != null && !layer.restrictions().isEmpty()) {
            shifts = intersect(shifts, windows(layer.restrictions(), zone, from, to));
        }
        return coalesce(intersect(shifts, List.of(new Span(from, to))));
    }

    /** The final schedule: a later layer replaces earlier ones where they overlap, overrides replace everything. */
    public static List<Shift> range(ScheduleDefinition def, ZoneId zone, List<OncallOverride> overrides, Instant from,
            Instant to) {
        if (!from.isBefore(to)) {
            return List.of();
        }
        List<Shift> result = new ArrayList<>();
        for (Layer layer : def.layers()) {
            List<Shift> covered = layer(layer, zone, from, to);
            if (!covered.isEmpty()) {
                result = subtract(result, covered.stream().map(s -> new Span(s.start(), s.end())).toList());
                result.addAll(covered);
            }
        }
        // The latest created override wins over the ones before it.
        for (OncallOverride o : overrides.stream().sorted(Comparator.comparing(OncallOverride::createdAt)).toList()) {
            Instant start = max(o.startAt(), from);
            Instant end = min(o.endAt(), to);
            if (start.isBefore(end)) {
                result = subtract(result, List.of(new Span(start, end)));
                result.add(new Shift(o.userId(), "", start, end, true));
            }
        }
        return coalesce(result);
    }

    /**
     * The one person on call at an instant, with the stacking {@link #range} renders. Returning everyone who covers it would
     * page the person an override was meant to relieve.
     */
    static Optional<Integer> at(ScheduleDefinition def, ZoneId zone, List<OncallOverride> overrides, Instant at) {
        return range(def, zone, overrides, at, at.plusNanos(1)).stream().filter(s -> s.covers(at)).map(Shift::userId).findFirst();
    }

    public static CurrentAndNext currentAndNext(ScheduleDefinition def, ZoneId zone, List<OncallOverride> overrides,
            Instant now) {
        Shift current = null;
        for (Shift s : range(def, zone, overrides, now, now.plus(LOOKAHEAD))) {
            if (s.covers(now)) {
                current = s;
            } else if (s.start().isAfter(now)) {
                return new CurrentAndNext(current, s);
            }
        }
        return new CurrentAndNext(current, null);
    }

    private static List<Shift> periods(Layer layer, ZoneId zone, Instant from, Instant to) {
        LocalDate start = Calendar.parseDate(layer.rotationStart());
        LocalTime handoff = Calendar.parseTime(layer.handoffTime());
        int days = switch (layer.rotationType()) {
            case "daily" -> 1;
            case "weekly" -> 7;
            case "custom" -> layer.intervalDays();
            default -> 0;
        };
        if (start == null || handoff == null || days < 1) {
            return List.of();
        }
        if (days == 7 && layer.rotationType().equals("weekly") && Calendar.isWeekday(layer.handoffDay())) {
            // Back to the handoff weekday, so period 0 is the week holding the rotation start.
            start = start.minusDays(Math.floorMod(start.getDayOfWeek().getValue() - layer.handoffDay(), 7));
        }
        LocalDate anchor = start;
        // An estimate by days, corrected so that boundary(k) <= from < boundary(k + 1).
        long elapsedSeconds = from.getEpochSecond() - Calendar.at(anchor, handoff, zone).getEpochSecond();
        long k = Math.floorDiv(Math.floorDiv(elapsedSeconds, Calendar.SECONDS_PER_DAY), days);
        while (Calendar.at(anchor.plusDays(k * days), handoff, zone).isAfter(from)) {
            k--;
        }
        while (!Calendar.at(anchor.plusDays((k + 1) * days), handoff, zone).isAfter(from)) {
            k++;
        }
        List<Shift> out = new ArrayList<>();
        Instant at = Calendar.at(anchor.plusDays(k * days), handoff, zone);
        while (at.isBefore(to)) {
            Instant end = Calendar.at(anchor.plusDays((k + 1) * days), handoff, zone);
            out.add(new Shift(layer.userIds().get(Math.floorMod(k, layer.userIds().size())), layer.id(), at, end, false));
            at = end;
            k++;
        }
        return out;
    }

    private static List<Span> windows(List<Restriction> restrictions, ZoneId zone, Instant from, Instant to) {
        List<Span> out = new ArrayList<>();
        for (Restriction r : restrictions) {
            LocalTime start = Calendar.parseTime(r.startTime());
            LocalTime end = Calendar.parseTime(r.endTime());
            if (start == null || end == null) {
                continue;
            }
            LocalDate today = from.atZone(zone).toLocalDate();
            // The configured times decide whether a window wraps: a daylight saving gap can collapse both ends into one
            // instant, which is no coverage, not a full day.
            boolean wraps = !end.isAfter(start);
            if (r.type().equals("daily")) {
                // One day early, for a window already in progress.
                expand(out, today.minusDays(1), 1, wraps ? 1 : 0, start, end, zone, from, to);
            } else if (r.type().equals("weekly") && Calendar.isWeekday(r.startDay()) && Calendar.isWeekday(r.endDay())) {
                int length = Math.floorMod(r.endDay() - r.startDay(), 7);
                int since = Math.floorMod(today.getDayOfWeek().getValue() - r.startDay(), 7);
                expand(out, today.minusDays(since + 7L), 7, length == 0 && wraps ? 7 : length, start, end, zone, from, to);
            }
        }
        return out;
    }

    private static void expand(List<Span> out, LocalDate first, int everyDays, int lengthDays, LocalTime startTime,
                               LocalTime endTime, ZoneId zone, Instant from, Instant to) {
        for (LocalDate day = first; ; day = day.plusDays(everyDays)) {
            Instant start = Calendar.at(day, startTime, zone);
            Instant end = Calendar.at(day.plusDays(lengthDays), endTime, zone);
            if (start.isAfter(to)) {
                return;
            }
            if (end.isAfter(start) && end.isAfter(from)) {
                out.add(new Span(max(start, from), min(end, to)));
            }
        }
    }

    private static List<Span> merge(List<Span> spans) {
        List<Span> out = new ArrayList<>();
        for (Span s : spans.stream().sorted(Comparator.comparing(Span::start)).toList()) {
            Span last = out.isEmpty() ? null : out.getLast();
            if (last != null && !s.start.isAfter(last.end)) {
                out.set(out.size() - 1, new Span(last.start, max(last.end, s.end)));
            } else {
                out.add(s);
            }
        }
        return out;
    }

    private static List<Shift> intersect(List<Shift> shifts, List<Span> windows) {
        List<Span> merged = merge(windows);
        List<Shift> out = new ArrayList<>();
        for (Shift shift : shifts) {
            for (Span w : merged) {
                Instant start = max(shift.start(), w.start);
                Instant end = min(shift.end(), w.end);
                if (start.isBefore(end)) {
                    out.add(shift.between(start, end));
                }
            }
        }
        return out;
    }

    private static List<Shift> subtract(List<Shift> shifts, List<Span> remove) {
        List<Span> merged = merge(remove);
        List<Shift> out = new ArrayList<>();
        for (Shift shift : shifts) {
            Instant start = shift.start();
            for (Span r : merged) {
                if (!r.end.isAfter(start) || !shift.end().isAfter(r.start)) {
                    continue;
                }
                if (r.start.isAfter(start)) {
                    out.add(shift.between(start, r.start));
                }
                start = r.end;
            }
            if (start.isBefore(shift.end())) {
                out.add(shift.between(start, shift.end()));
            }
        }
        return out;
    }

    private static List<Shift> coalesce(List<Shift> shifts) {
        List<Shift> out = new ArrayList<>();
        for (Shift s : shifts.stream().sorted(Comparator.comparing(Shift::start)).toList()) {
            Shift last = out.isEmpty() ? null : out.getLast();
            if (last != null && s.userId() == last.userId() && s.layerId().equals(last.layerId())
                    && s.isOverride() == last.isOverride() && s.start().equals(last.end())) {
                out.set(out.size() - 1, last.between(last.start(), s.end()));
            } else {
                out.add(s);
            }
        }
        return out;
    }

    private static Instant max(Instant a, Instant b) {
        return a.isAfter(b) ? a : b;
    }

    private static Instant min(Instant a, Instant b) {
        return a.isBefore(b) ? a : b;
    }
}
