package com.tracewayapp.traceway.queries.template;

import com.tracewayapp.traceway.queries.text.GoStrings;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** The functions every Go template has. {@code and} and {@code or} are the executor's, as they stop at the first answer. */
final class Builtins {
    static final Map<String, Function> ALL = Stream.of(
        Function.variadic("and", null, Type.REFLECT, Type.REFLECT),
        Function.variadic("or", null, Type.REFLECT, Type.REFLECT),
        Function.variadic("call", null, Type.REFLECT, Type.REFLECT),
        Function.of("not", a -> Value.of(!a.getFirst().isTrue()), Type.REFLECT),
        Function.of("len", a -> length(a.getFirst()), Type.REFLECT),
        Function.variadic("index", a -> index(a.getFirst(), a.subList(1, a.size())), Type.REFLECT, Type.REFLECT),
        Function.variadic("slice", a -> slice(a.getFirst(), a.subList(1, a.size())), Type.REFLECT, Type.REFLECT),
        Function.variadic("eq", a -> Value.of(equal(a.getFirst(), a.subList(1, a.size()))), Type.REFLECT, Type.REFLECT),
        Function.of("ne", a -> Value.of(!equal(a.getFirst(), a.subList(1, 2))), Type.REFLECT, Type.REFLECT),
        Function.of("lt", a -> Value.of(less(a.get(0), a.get(1))), Type.REFLECT, Type.REFLECT),
        Function.of("le", a -> Value.of(lessOrEqual(a.get(0), a.get(1))), Type.REFLECT, Type.REFLECT),
        Function.of("gt", a -> Value.of(!lessOrEqual(a.get(0), a.get(1))), Type.REFLECT, Type.REFLECT),
        Function.of("ge", a -> Value.of(!less(a.get(0), a.get(1))), Type.REFLECT, Type.REFLECT)
    ).collect(Collectors.toMap(Function::name, f -> f));

    private enum Kind { NONE, BOOL, COMPLEX, INT, FLOAT, STRING, UINT }

    private Builtins() {}

    private static Kind kind(Value value) {
        return switch (value.type()) {
            case BOOL -> Kind.BOOL;
            case INT, INT64, DURATION, MONTH, WEEKDAY -> Kind.INT;
            case UINT8 -> Kind.UINT;
            case FLOAT64 -> Kind.FLOAT;
            case COMPLEX128 -> Kind.COMPLEX;
            case STRING -> Kind.STRING;
            case null, default -> Kind.NONE;
        };
    }

    private static Value length(Value value) {
        return switch (value.type()) {
            case STRING -> Value.ofInt(GoStrings.utf8Length(value.string()));
            case MAP -> Value.ofInt(value.map().size());
            // Go's message comes from calling a method of an empty reflect.Value.
            case null -> throw new TemplateException("reflect: call of reflect.Value.Type on zero Value");
            default -> throw new TemplateException("len of type " + value.type());
        };
    }

    private static int position(Value index, int length) {
        if (index.isNil()) {
            throw new TemplateException("cannot index slice/array with nil");
        }
        if (!index.type().isInteger()) {
            throw new TemplateException("cannot index slice/array with type " + index.type());
        }
        long n = index.integer();
        if (n < 0 || n > length) {
            throw new TemplateException("index out of range: " + n);
        }
        return (int) n;
    }

    private static Value index(Value item, List<Value> indexes) {
        if (item.isNil()) {
            throw new TemplateException("index of untyped nil");
        }
        for (Value index : indexes) {
            switch (item.type()) {
                case STRING -> {
                    byte[] bytes = GoStrings.toBytes(item.string());
                    int at = position(index, bytes.length);
                    if (at == bytes.length) {
                        throw new TemplateException("reflect: string index out of range");
                    }
                    item = new Value(Type.UINT8, (long) (bytes[at] & 0xff));
                }
                case MAP -> {
                    if (index.isNil()) {
                        throw new TemplateException("value is nil; should be of type string");
                    }
                    if (index.type() != Type.STRING) {
                        throw new TemplateException("value has type " + index.type() + "; should be string");
                    }
                    item = Value.of(item.map().getOrDefault(index.string(), ""));
                }
                default -> throw new TemplateException("can't index item of type " + item.type());
            }
        }
        return item;
    }

    private static Value slice(Value item, List<Value> indexes) {
        if (item.isNil()) {
            throw new TemplateException("slice of untyped nil");
        }
        if (indexes.size() > 3) {
            throw new TemplateException("too many slice indexes: " + indexes.size());
        }
        if (item.type() != Type.STRING) {
            throw new TemplateException("can't slice item of type " + item.type());
        }
        if (indexes.size() == 3) {
            throw new TemplateException("cannot 3-index slice a string");
        }
        byte[] bytes = GoStrings.toBytes(item.string());
        int from = indexes.isEmpty() ? 0 : position(indexes.getFirst(), bytes.length);
        int to = indexes.size() < 2 ? bytes.length : position(indexes.get(1), bytes.length);
        if (from > to) {
            throw new TemplateException("invalid slice index: " + from + " > " + to);
        }
        return Value.of(GoStrings.fromBytes(bytes, from, to));
    }

    private static TemplateException incompatible(Value a, Value b) {
        return new TemplateException("incompatible types for comparison: " + a.type() + " and " + b.type());
    }

    private static boolean equal(Value first, List<Value> others) {
        if (others.isEmpty()) {
            throw new TemplateException("missing argument for comparison");
        }
        for (Value other : others) {
            if (equal(first, other)) {
                return true;
            }
        }
        return false;
    }

    private static boolean equal(Value a, Value b) {
        Kind ka = kind(a);
        Kind kb = kind(b);
        if (ka != kb) {
            if (ka == Kind.INT && kb == Kind.UINT || ka == Kind.UINT && kb == Kind.INT) {
                return a.integer() == b.integer();
            }
            if (!a.isNil() && !b.isNil()) {
                throw incompatible(a, b);
            }
            return false;
        }
        if (ka == Kind.FLOAT) {
            return a.number() == b.number();
        }
        if (ka != Kind.NONE || a.isNil() || b.isNil()) {
            return java.util.Objects.equals(a.data(), b.data());
        }
        if (a.type() != b.type()) {
            throw new TemplateException("non-comparable types " + Printer.print(List.of(a)) + ": " + a.type() + ", " + b.type()
                + ": " + Printer.print(List.of(b)));
        }
        if (b.type() == Type.MAP) {
            throw new TemplateException("non-comparable type " + Printer.print(List.of(b)) + ": " + b.type());
        }
        return a.data().equals(b.data());
    }

    private static Kind comparable(Value value) {
        Kind kind = kind(value);
        if (kind == Kind.NONE) {
            throw new TemplateException("invalid type for comparison");
        }
        return kind;
    }

    private static boolean less(Value a, Value b) {
        Kind ka = comparable(a);
        Kind kb = comparable(b);
        boolean integers = (ka == Kind.INT || ka == Kind.UINT) && (kb == Kind.INT || kb == Kind.UINT);
        if (ka != kb && !integers) {
            throw incompatible(a, b);
        }
        if (integers) {
            return a.integer() < b.integer();
        }
        return switch (ka) {
            case FLOAT -> a.number() < b.number();
            case STRING -> GoStrings.compare(a.string(), b.string()) < 0;
            default -> throw new TemplateException("invalid type for comparison");
        };
    }

    private static boolean lessOrEqual(Value a, Value b) {
        return less(a, b) || equal(a, b);
    }
}
