package com.tracewayapp.traceway.queries.template;

import com.tracewayapp.traceway.queries.text.GoStrings;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** One rendering of a template, as {@code text/template} executes it. */
final class Execution {
    private record Variable(String name, Value[] value) {}

    private final Template template;
    private final Value data;
    private final int maxBytes;
    private final String tooLong;
    private final StringBuilder out = new StringBuilder();
    private int bytes;
    private final List<Variable> variables = new ArrayList<>();
    /** The node an error is reported at. */
    private Node current;

    Execution(Template template, Map<String, String> data, int maxBytes, String tooLong) {
        this.template = template;
        this.data = Value.of(data);
        this.maxBytes = maxBytes;
        this.tooLong = tooLong;
    }

    String run() {
        variables.add(new Variable("$", new Value[] {data}));
        block(data, template.root);
        String text = out.toString();
        // Raw bytes written one after another can form a character.
        return GoStrings.isValidUtf8(text) ? text : GoStrings.fromBytes(GoStrings.toBytes(text));
    }

    private TemplateException error(String problem) {
        return template.error(current, problem);
    }

    private void write(String text) {
        bytes += GoStrings.utf8Length(text);
        if (bytes > maxBytes) {
            throw new TemplateException(tooLong);
        }
        out.append(text);
    }

    private void block(Value dot, Node.Block block) {
        for (Node node : block.nodes()) {
            current = node;
            switch (node) {
                case Node.Text text -> write(text.text());
                case Node.Action action -> {
                    Value value = pipeline(dot, action.pipe());
                    if (action.pipe().declared().isEmpty()) {
                        write(value.isNil() ? "<no value>" : Printer.print(List.of(value)));
                    }
                }
                case Node.Branch branch -> branch(dot, branch);
                default -> throw error("unknown node: " + node);
            }
        }
    }

    private void branch(Value dot, Node.Branch branch) {
        int mark = variables.size();
        Value value = pipeline(dot, branch.pipe());
        if (value.isTrue()) {
            block(branch.keyword().equals("with") ? value : dot, branch.body());
        } else if (branch.otherwise() != null) {
            block(dot, branch.otherwise());
        }
        variables.subList(mark, variables.size()).clear();
    }

    private Value pipeline(Value dot, Node.Pipe pipe) {
        current = pipe;
        Value value = null;
        for (Node.Command command : pipe.commands()) {
            value = command(dot, command, value);
        }
        for (Node.Variable variable : pipe.declared()) {
            String name = variable.path().getFirst();
            if (pipe.assigns()) {
                variable(name)[0] = value;
            } else {
                variables.add(new Variable(name, new Value[] {value}));
            }
        }
        return value;
    }

    private Value[] variable(String name) {
        for (int i = variables.size() - 1; i >= 0; i--) {
            if (variables.get(i).name.equals(name)) {
                return variables.get(i).value;
            }
        }
        throw error("undefined variable: " + name);
    }

    private void requireNoArguments(List<Node> arguments, Value last) {
        if (arguments.size() > 1 || last != null) {
            throw error("can't give argument to non-function " + arguments.getFirst());
        }
    }

    /** @param last the value of the previous command of the pipeline, null for the first one */
    private Value command(Value dot, Node.Command command, Value last) {
        List<Node> arguments = command.arguments();
        Node first = arguments.getFirst();
        switch (first) {
            case Node.Field field -> {
                return field(dot, field, arguments, last);
            }
            case Node.Chain chain -> {
                return chain(dot, chain, arguments, last);
            }
            case Node.Identifier identifier -> {
                return function(dot, identifier, command, arguments, last);
            }
            case Node.Pipe pipe -> {
                requireNoArguments(arguments, last);
                return pipeline(dot, pipe);
            }
            case Node.Variable variable -> {
                return variable(dot, variable, arguments, last);
            }
            default -> { }
        }
        current = first;
        requireNoArguments(arguments, last);
        return switch (first) {
            case Node.Dot _ -> dot;
            case Node.Nil _ -> throw error("nil is not a command");
            default -> constant(first);
        };
    }

    private Value constant(Node node) {
        current = node;
        return switch (node) {
            case Node.Bool bool -> Value.of(bool.value());
            case Node.StringText text -> Value.of(text.value());
            case Node.NumberText number -> number(number);
            default -> throw error("can't evaluate command " + GoStrings.quote(node.toString()));
        };
    }

    private Value number(Node.NumberText constant) {
        if (constant.complex() != null) {
            return new Value(Type.COMPLEX128, constant.complex());
        }
        String text = constant.text();
        boolean isHexadecimal = text.length() > 2 && (text.startsWith("0x") || text.startsWith("0X")) && !GoStrings.containsAny(text, "pP");
        if (constant.number() != null && !isHexadecimal && !text.startsWith("'") && GoStrings.containsAny(text, ".eEpP")) {
            return Value.of(constant.number());
        }
        if (constant.integer() == null) {
            throw error(text + " overflows int");
        }
        return Value.ofInt(constant.integer());
    }

    private Value field(Value dot, Node.Field field, List<Node> arguments, Value last) {
        current = field;
        return path(dot, dot, field, field.path(), arguments, last);
    }

    private Value chain(Value dot, Node.Chain chain, List<Node> arguments, Value last) {
        current = chain;
        Value receiver = argument(dot, null, chain.node());
        return path(dot, receiver, chain, chain.path(), arguments, last);
    }

    private Value variable(Value dot, Node.Variable variable, List<Node> arguments, Value last) {
        current = variable;
        List<String> path = variable.path();
        Value value = variable(path.getFirst())[0];
        if (path.size() == 1) {
            if (arguments != null) {
                requireNoArguments(arguments, last);
            }
            return value;
        }
        return path(dot, value, variable, path.subList(1, path.size()), arguments, last);
    }

    private Value path(Value dot, Value receiver, Node node, List<String> path, List<Node> arguments, Value last) {
        Value value = receiver;
        for (int i = 0; i < path.size(); i++) {
            boolean isLast = i == path.size() - 1;
            value = member(dot, path.get(i), node, isLast ? arguments : null, isLast ? last : null, value);
        }
        return value;
    }

    private Value member(Value dot, String name, Node node, List<Node> arguments, Value last, Value receiver) {
        if (receiver.isNil()) {
            return Value.NIL;
        }
        Function method;
        try {
            method = Methods.find(receiver, name);
        } catch (TemplateException e) {
            throw error(e.getMessage());
        }
        if (method != null) {
            return call(dot, method, node, arguments, last);
        }
        if (receiver.type() == Type.MAP) {
            if (arguments != null && arguments.size() > 1 || last != null) {
                throw error(name + " is not a method but has arguments");
            }
            return Value.of(receiver.map().getOrDefault(name, ""));
        }
        if (receiver.type() == Type.TIME && List.of("wall", "ext", "loc").contains(name)) {
            throw error(name + " is an unexported field of struct type time.Time");
        }
        throw error("can't evaluate field " + name + " in type " + receiver.type());
    }

    private Value function(Value dot, Node.Identifier identifier, Node command, List<Node> arguments, Value last) {
        current = identifier;
        Function function = template.functions.get(identifier.name());
        if (function != null) {
            return call(dot, function, command, arguments, last);
        }
        function = Builtins.ALL.get(identifier.name());
        if (function.body() != null) {
            return call(dot, function, command, arguments, last);
        }
        requireCount(function, arguments, last);
        List<Node> given = arguments.subList(1, arguments.size());
        return function.name().equals("call") ? callValue(dot, command, given, last) : decide(dot, function.name(), given, last);
    }

    /** {@code and} and {@code or}: the first argument that decides, else the last one. */
    private Value decide(Value dot, String name, List<Node> arguments, Value last) {
        Value value = Value.NIL;
        for (Node node : arguments) {
            value = argument(dot, Type.REFLECT, node);
            if (value.isTrue() == name.equals("or")) {
                return value;
            }
        }
        return last == null ? value : last;
    }

    /** {@code call} needs a function value, and no value of a template is one. */
    private Value callValue(Value dot, Node command, List<Node> arguments, Value last) {
        List<Value> values = new ArrayList<>();
        for (Node node : arguments) {
            values.add(argument(dot, Type.REFLECT, node));
        }
        Value callee = values.isEmpty() ? last : values.getFirst();
        String name = !arguments.isEmpty() ? arguments.getFirst().toString()
            : callee.isNil() ? "<invalid Value>" : callee.type() == Type.STRING ? callee.string() : "<" + callee.type() + " Value>";
        current = command;
        throw error("error calling call: " + (callee.isNil() ? "call of nil" : "non-function " + name + " of type " + callee.type()));
    }

    private void requireCount(Function function, List<Node> arguments, Value last) {
        int given = arguments == null ? 0 : arguments.size() - 1;
        int count = given + (last == null ? 0 : 1);
        int fixed = function.parameters().size();
        if (function.rest() != null && count < fixed) {
            throw error("wrong number of args for " + function.name() + ": want at least " + fixed + " got " + given);
        }
        if (function.rest() == null && count != fixed) {
            throw error("wrong number of args for " + function.name() + ": want " + fixed + " got " + count);
        }
    }

    private Value call(Value dot, Function function, Node node, List<Node> arguments, Value last) {
        requireCount(function, arguments, last);
        List<Node> given = arguments == null ? List.of() : arguments.subList(1, arguments.size());
        List<Value> values = new ArrayList<>(given.size() + 1);
        for (Node argument : given) {
            values.add(argument(dot, typeOf(function, values.size()), argument));
        }
        if (last != null) {
            values.add(assignable(last, typeOf(function, values.size())));
        }
        try {
            return function.body().call(values);
        } catch (TemplateException e) {
            current = node;
            throw error("error calling " + function.name() + ": " + e.getMessage());
        }
    }

    private static Type typeOf(Function function, int parameter) {
        return parameter < function.parameters().size() ? function.parameters().get(parameter) : function.rest();
    }

    /** @param type of the parameter, null for any */
    private Value assignable(Value value, Type type) {
        if (type == null || type.takesAnything() || value.type() == type) {
            return value;
        }
        if (value.isNil()) {
            if (type.canBeNil()) {
                return value;
            }
            throw error("invalid value; expected " + type);
        }
        throw error("wrong type for value; expected " + type + "; got " + value.type());
    }

    private Value argument(Value dot, Type type, Node node) {
        current = node;
        return switch (node) {
            case Node.Dot _ -> assignable(dot, type);
            case Node.Nil _ -> {
                if (!type.canBeNil()) {
                    throw error("cannot assign nil to " + type);
                }
                yield Value.NIL;
            }
            case Node.Field field -> assignable(field(dot, field, null, null), type);
            case Node.Variable variable -> assignable(variable(dot, variable, null, null), type);
            case Node.Pipe pipe -> assignable(pipeline(dot, pipe), type);
            case Node.Identifier identifier -> assignable(function(dot, identifier, identifier, List.of(identifier), null), type);
            case Node.Chain chain -> assignable(chain(dot, chain, null, null), type);
            default -> type.takesAnything() ? constant(node) : typedConstant(node, type);
        };
    }

    /** A constant given to a typed parameter: {@code 1} is a float where one is wanted. */
    private Value typedConstant(Node node, Type type) {
        Node.NumberText number = node instanceof Node.NumberText n ? n : null;
        return switch (type) {
            case BOOL -> {
                if (node instanceof Node.Bool bool) {
                    yield Value.of(bool.value());
                }
                throw error("expected bool; found " + node);
            }
            case STRING -> {
                if (node instanceof Node.StringText text) {
                    yield Value.of(text.value());
                }
                throw error("expected string; found " + node);
            }
            case FLOAT64 -> {
                if (number != null && number.number() != null) {
                    yield Value.of(number.number());
                }
                throw error("expected float; found " + node);
            }
            case INT, INT64, DURATION, MONTH, WEEKDAY -> {
                if (number != null && number.integer() != null) {
                    yield new Value(type, number.integer());
                }
                throw error("expected integer; found " + node);
            }
            default -> throw error("can't handle " + node + " for arg of type " + type);
        };
    }
}
