package com.tracewayapp.traceway.queries.template;

import java.util.List;
import java.util.stream.Collectors;

/** A node of a parsed template. {@link #toString()} is the source an error message quotes. */
sealed interface Node {
    /** The offset in the template's text. */
    int position();

    record Block(int position, List<Node> nodes) implements Node {
        @Override
        public String toString() {
            return nodes.stream().map(Node::toString).collect(Collectors.joining());
        }
    }

    record Text(int position, String text) implements Node {
        @Override
        public String toString() {
            return text;
        }
    }

    record Action(int position, Pipe pipe) implements Node {
        @Override
        public String toString() {
            return "{{" + pipe + "}}";
        }
    }

    /** {@code if}, {@code with} or {@code range}; {@code otherwise} is null without an else. */
    record Branch(String keyword, int position, Pipe pipe, Block body, Block otherwise) implements Node {
        @Override
        public String toString() {
            return "{{" + keyword + " " + pipe + "}}" + body + (otherwise == null ? "" : "{{else}}" + otherwise) + "{{end}}";
        }
    }

    /** A {@code template} or {@code block} action, which are parsed only to be refused. */
    record TemplateCall(int position) implements Node {}

    /** {@code break} or {@code continue}. */
    record Jump(int position, String keyword) implements Node {
        @Override
        public String toString() {
            return "{{" + keyword + "}}";
        }
    }

    record End(int position) implements Node {
        @Override
        public String toString() {
            return "{{end}}";
        }
    }

    record Else(int position) implements Node {
        @Override
        public String toString() {
            return "{{else}}";
        }
    }

    record Pipe(int position, List<Variable> declared, boolean assigns, List<Command> commands) implements Node {
        @Override
        public String toString() {
            String text = commands.stream().map(Command::toString).collect(Collectors.joining(" | "));
            if (declared.isEmpty()) {
                return text;
            }
            return declared.stream().map(Variable::toString).collect(Collectors.joining(", ")) + (assigns ? " = " : " := ") + text;
        }
    }

    record Command(int position, List<Node> arguments) implements Node {
        @Override
        public String toString() {
            return arguments.stream().map(a -> a instanceof Pipe ? "(" + a + ")" : a.toString()).collect(Collectors.joining(" "));
        }
    }

    record Identifier(int position, String name) implements Node {
        @Override
        public String toString() {
            return name;
        }
    }

    /** {@code $x.a.b}: the variable's name with its dollar sign, then the fields. */
    record Variable(int position, List<String> path) implements Node {
        @Override
        public String toString() {
            return String.join(".", path);
        }
    }

    record Dot(int position) implements Node {
        @Override
        public String toString() {
            return ".";
        }
    }

    record Nil(int position) implements Node {
        @Override
        public String toString() {
            return "nil";
        }
    }

    record Field(int position, List<String> path) implements Node {
        @Override
        public String toString() {
            return "." + String.join(".", path);
        }
    }

    /** Fields of a function call or of a parenthesized pipeline. */
    record Chain(int position, Node node, List<String> path) implements Node {
        @Override
        public String toString() {
            return (node instanceof Pipe ? "(" + node + ")" : node.toString()) + "." + String.join(".", path);
        }
    }

    record Bool(int position, boolean value) implements Node {
        @Override
        public String toString() {
            return Boolean.toString(value);
        }
    }

    record StringText(int position, String quoted, String value) implements Node {
        @Override
        public String toString() {
            return quoted;
        }
    }

    /** A number constant with its value in every type that can hold it; the others are null. */
    record NumberText(int position, String text, Long integer, Long unsigned, Double number, Value.Complex complex) implements Node {
        @Override
        public String toString() {
            return text;
        }
    }
}
