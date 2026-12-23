package com.tracewayapp.traceway.queries.template;

import com.tracewayapp.traceway.queries.text.GoDuration;
import java.math.BigInteger;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** The methods templates can call on times, durations, months, weekdays and locations. */
final class Methods {
    private record Method(List<Type> parameters, java.util.function.BiFunction<Value, List<Value>, Value> body) {}

    private static final Map<Type, Map<String, Method>> METHODS = new HashMap<>();
    /** Methods of time.Time with more results than a template function may have. */
    private static final Map<String, String> UNUSABLE = Map.of(
        "Clock", "function Clock has 3 return values; should be 1 or 2",
        "Date", "function Date has 3 return values; should be 1 or 2",
        "ISOWeek", "invalid function signature for ISOWeek: second return value should be error; is int",
        "Zone", "invalid function signature for Zone: second return value should be error; is int",
        "ZoneBounds", "invalid function signature for ZoneBounds: second return value should be error; is time.Time");

    static {
        time();
        duration();
        for (Type type : List.of(Type.MONTH, Type.WEEKDAY)) {
            add(type, "String", (v, a) -> Value.of(Printer.name(v)));
        }
        add(Type.LOCATION, "String", (v, a) -> Value.of(v.data().toString()));
    }

    private Methods() {}

    private static void add(Type type, String name, java.util.function.BiFunction<Value, List<Value>, Value> body, Type... parameters) {
        METHODS.computeIfAbsent(type, t -> new HashMap<>()).put(name, new Method(List.of(parameters), body));
    }

    private static void number(String name, Function<GoMoment, Number> read) {
        add(Type.TIME, name, (v, a) -> Value.ofInt(read.apply(v.time()).longValue()));
    }

    private static void compare(String name, java.util.function.IntPredicate is) {
        add(Type.TIME, name, (v, a) -> Value.of(is.test(v.time().compare(a.getFirst().time()))), Type.TIME);
    }

    private static void time() {
        number("Year", t -> t.dateTime().getYear());
        number("Day", t -> t.dateTime().getDayOfMonth());
        number("YearDay", t -> t.dateTime().getDayOfYear());
        number("Hour", t -> t.dateTime().getHour());
        number("Minute", t -> t.dateTime().getMinute());
        number("Second", t -> t.dateTime().getSecond());
        number("Nanosecond", GoMoment::nanos);
        add(Type.TIME, "Month", (v, a) -> new Value(Type.MONTH, (long) v.time().dateTime().getMonthValue()));
        add(Type.TIME, "Weekday", (v, a) -> new Value(Type.WEEKDAY, (long) v.time().dateTime().getDayOfWeek().getValue() % 7));
        add(Type.TIME, "Unix", (v, a) -> Value.ofInt64(v.time().seconds()));
        add(Type.TIME, "UnixMilli", (v, a) -> Value.ofInt64(v.time().unixMilli()));
        add(Type.TIME, "UnixMicro", (v, a) -> Value.ofInt64(v.time().unixMicro()));
        add(Type.TIME, "UnixNano", (v, a) -> Value.ofInt64(v.time().unixNano()));
        compare("After", c -> c > 0);
        compare("Before", c -> c < 0);
        compare("Equal", c -> c == 0);
        add(Type.TIME, "Compare", (v, a) -> Value.ofInt(v.time().compare(a.getFirst().time())), Type.TIME);
        add(Type.TIME, "Sub", (v, a) -> duration(v.time().minus(a.getFirst().time())), Type.TIME);
        add(Type.TIME, "Add", (v, a) -> Value.of(v.time().plusNanos(a.getFirst().integer())), Type.DURATION);
        add(Type.TIME, "AddDate", (v, a) -> Value.of(v.time().plusDate(a.get(0).integer(), a.get(1).integer(), a.get(2).integer())),
            Type.INT, Type.INT, Type.INT);
        add(Type.TIME, "Truncate", (v, a) -> Value.of(rounded(v.time(), a.getFirst().integer(), false)), Type.DURATION);
        add(Type.TIME, "Round", (v, a) -> Value.of(rounded(v.time(), a.getFirst().integer(), true)), Type.DURATION);
        add(Type.TIME, "Format", (v, a) -> Value.of(TimeLayout.format(v.time(), a.getFirst().string())), Type.STRING);
        add(Type.TIME, "String", (v, a) -> Value.of(v.time().toString()));
        add(Type.TIME, "UTC", (v, a) -> Value.of(v.time().in(GoMoment.UTC)));
        add(Type.TIME, "Local", (v, a) -> Value.of(v.time().in(GoMoment.LOCAL)));
        add(Type.TIME, "In", (v, a) -> {
            if (a.getFirst().isNil()) {
                throw new TemplateException("time: missing Location in call to Time.In");
            }
            return Value.of(v.time().in((GoMoment.Location) a.getFirst().data()));
        }, Type.LOCATION);
        add(Type.TIME, "Location", (v, a) -> new Value(Type.LOCATION, v.time().location()));
        add(Type.TIME, "IsZero", (v, a) -> Value.of(v.time().compare(GoMoment.ZERO) == 0));
        add(Type.TIME, "IsDST", (v, a) -> Value.of(v.time().location().zone().getRules().isDaylightSavings(v.time().instant())));
    }

    private static Value duration(long nanos) {
        return new Value(Type.DURATION, nanos);
    }

    /** Rounds from year 1, half up. */
    private static GoMoment rounded(GoMoment time, long unit, boolean nearest) {
        if (unit <= 0) {
            return time;
        }
        long rest = BigInteger.valueOf(time.seconds() - GoMoment.ZERO.seconds()).multiply(BigInteger.valueOf(GoDuration.SECOND))
            .add(BigInteger.valueOf(time.nanos())).mod(BigInteger.valueOf(unit)).longValue();
        return time.plusNanos(nearest && rest >= unit - rest ? unit - rest : -rest);
    }

    private static void duration() {
        Map<String, Long> units = Map.of("Hours", GoDuration.HOUR, "Minutes", GoDuration.MINUTE, "Seconds", GoDuration.SECOND);
        units.forEach((name, unit) -> add(Type.DURATION, name, (v, a) ->
            Value.of((double) (v.integer() / unit) + (double) (v.integer() % unit) / unit)));
        add(Type.DURATION, "Milliseconds", (v, a) -> Value.ofInt64(v.integer() / GoDuration.MILLISECOND));
        add(Type.DURATION, "Microseconds", (v, a) -> Value.ofInt64(v.integer() / 1000));
        add(Type.DURATION, "Nanoseconds", (v, a) -> Value.ofInt64(v.integer()));
        add(Type.DURATION, "Abs", (v, a) -> duration(v.integer() == Long.MIN_VALUE ? Long.MAX_VALUE : Math.abs(v.integer())));
        add(Type.DURATION, "Truncate", (v, a) -> {
            long unit = a.getFirst().integer();
            return duration(unit <= 0 ? v.integer() : v.integer() - v.integer() % unit);
        }, Type.DURATION);
        add(Type.DURATION, "Round", (v, a) -> duration(rounded(v.integer(), a.getFirst().integer())), Type.DURATION);
        add(Type.DURATION, "String", (v, a) -> Value.of(Printer.name(v)));
    }

    /** Rounds to the nearest multiple, halves away from zero. */
    private static long rounded(long nanos, long unit) {
        if (unit <= 0) {
            return nanos;
        }
        BigInteger[] parts = BigInteger.valueOf(nanos).abs().divideAndRemainder(BigInteger.valueOf(unit));
        BigInteger count = parts[1].shiftLeft(1).compareTo(BigInteger.valueOf(unit)) >= 0 ? parts[0].add(BigInteger.ONE) : parts[0];
        BigInteger result = count.multiply(BigInteger.valueOf(unit)).multiply(BigInteger.valueOf(Long.signum(nanos)));
        if (result.bitLength() > 63) {
            return nanos < 0 ? Long.MIN_VALUE : Long.MAX_VALUE;
        }
        return result.longValue();
    }

    /** The method bound to its receiver, null when the type has none of that name. */
    static com.tracewayapp.traceway.queries.template.Function find(Value receiver, String name) {
        if (receiver.type() == Type.TIME && UNUSABLE.containsKey(name)) {
            throw new TemplateException(UNUSABLE.get(name));
        }
        Method method = METHODS.getOrDefault(receiver.type(), Map.of()).get(name);
        return method == null ? null : new com.tracewayapp.traceway.queries.template.Function(name, method.parameters, null,
            arguments -> method.body.apply(receiver, arguments));
    }
}
