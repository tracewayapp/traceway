package com.tracewayapp.traceway.query.template;

import com.tracewayapp.traceway.query.template.Token.Kind;
import com.tracewayapp.traceway.query.text.ByteText;
import com.tracewayapp.traceway.util.Strings;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Parses a template as {@code text/template/parse} does, with its messages. */
final class TemplateParser {
    private static final int MAX_DEPTH = 10_000;

    private final List<Token> tokens;
    private final Set<String> functions;
    private final Map<String, Node.Block> definitions = new HashMap<>();
    private int read;
    /** Tokens given back: up to three, and Go reports errors on the line of the first. */
    private final Token[] ahead = new Token[3];
    private int peeked;
    private Scope scope = new Scope("");
    private int actionLine;

    /** What {@code define} and {@code block} have of their own. */
    private static final class Scope {
        private String name;
        private Node.Block root;
        private final List<String> variables = new ArrayList<>(List.of("$"));
        private int rangeDepth;
        private int depth;

        Scope(String name) {
            this.name = name;
        }
    }

    private TemplateParser(String text, Set<String> functions) {
        this.tokens = TemplateLexer.lex(text);
        this.functions = functions;
        this.ahead[0] = new Token(Kind.ERROR, 0, "", 0);
    }

    static Node.Block parse(String text, Set<String> functions) {
        TemplateParser parser = new TemplateParser(text, functions);
        parser.root();
        parser.define();
        return parser.definitions.get("");
    }

    private Token next() {
        if (peeked > 0) {
            peeked--;
        } else {
            ahead[0] = read < tokens.size() ? tokens.get(read++) : new Token(Kind.EOF, 0, "EOF", ahead[0].line());
        }
        return ahead[peeked];
    }

    private void backup() {
        peeked++;
    }

    private void backup2(Token first) {
        ahead[1] = first;
        peeked = 2;
    }

    private void backup3(Token first, Token second) {
        ahead[1] = second;
        ahead[2] = first;
        peeked = 3;
    }

    private Token peek() {
        if (peeked == 0) {
            next();
            peeked = 1;
        }
        return ahead[peeked - 1];
    }

    private Token nextNonSpace() {
        Token token;
        do {
            token = next();
        } while (token.kind() == Kind.SPACE);
        return token;
    }

    private Token peekNonSpace() {
        Token token = nextNonSpace();
        backup();
        return token;
    }

    private TemplateException error(String message) {
        return new TemplateException("template: :" + ahead[0].line() + ": " + message);
    }

    private TemplateException unexpected(Token token, String context) {
        if (token.kind() != Kind.ERROR) {
            return error("unexpected " + token + " in " + context);
        }
        String extra = "";
        if (actionLine != 0 && actionLine != token.line()) {
            extra = (token.text().endsWith(" action") ? "" : " in action") + " started at :" + actionLine;
        }
        return error(token + extra);
    }

    private Token expect(Kind kind, String context) {
        Token token = nextNonSpace();
        if (token.kind() != kind) {
            throw unexpected(token, context);
        }
        return token;
    }

    /** Adds the finished template to the set, as {@code Tree.add}. */
    private void define() {
        Node.Block defined = definitions.get(scope.name);
        if (defined == null || isEmpty(defined)) {
            definitions.put(scope.name, scope.root);
        } else if (!isEmpty(scope.root)) {
            throw error("template: multiple definition of template " + ByteText.quote(scope.name));
        }
    }

    private static boolean isEmpty(Node node) {
        return switch (node) {
            case Node.Block block -> block.nodes().stream().allMatch(TemplateParser::isEmpty);
            case Node.Text text -> Strings.trimSpace(text.text()).isEmpty();
            default -> false;
        };
    }

    private void root() {
        List<Node> nodes = new ArrayList<>();
        Node.Block root = new Node.Block(peek().position(), nodes);
        while (peek().kind() != Kind.EOF) {
            if (peek().kind() == Kind.LEFT_DELIMITER) {
                Token delimiter = next();
                if (nextNonSpace().kind() == Kind.DEFINE) {
                    definition();
                    continue;
                }
                backup2(delimiter);
            }
            Node node = textOrAction();
            if (node instanceof Node.End || node instanceof Node.Else) {
                throw error("unexpected " + node);
            }
            nodes.add(node);
        }
        scope.root = root;
    }

    private void definition() {
        String context = "define clause";
        Token name = nextNonSpace();
        if (name.kind() != Kind.STRING && name.kind() != Kind.RAW_STRING) {
            throw unexpected(name, context);
        }
        String unquoted = unquote(name);
        expect(Kind.RIGHT_DELIMITER, context);
        nested(unquoted, context);
    }

    private void nested(String name, String context) {
        Scope outer = scope;
        scope = new Scope(name);
        Items items = items();
        if (!(items.end instanceof Node.End)) {
            throw error("unexpected " + items.end + " in " + context);
        }
        scope.root = items.block;
        define();
        scope = outer;
    }

    private String unquote(Token token) {
        String value = ByteText.unquote(token.text());
        if (value == null) {
            throw error("invalid syntax");
        }
        return value;
    }

    private record Items(Node.Block block, Node end) {}

    private Items items() {
        List<Node> nodes = new ArrayList<>();
        Node.Block block = new Node.Block(peekNonSpace().position(), nodes);
        while (peekNonSpace().kind() != Kind.EOF) {
            Node node = textOrAction();
            if (node instanceof Node.End || node instanceof Node.Else) {
                return new Items(block, node);
            }
            nodes.add(node);
        }
        throw error("unexpected EOF");
    }

    private Node textOrAction() {
        Token token = nextNonSpace();
        if (token.kind() == Kind.TEXT) {
            return new Node.Text(token.position(), token.text());
        }
        if (token.kind() != Kind.LEFT_DELIMITER) {
            throw unexpected(token, "input");
        }
        actionLine = token.line();
        Node node = action();
        actionLine = 0;
        return node;
    }

    private Node action() {
        Token token = nextNonSpace();
        return switch (token.kind()) {
            case BLOCK -> block();
            case BREAK, CONTINUE -> jump(token);
            case ELSE -> otherwise();
            case END -> new Node.End(expect(Kind.RIGHT_DELIMITER, "end").position());
            case IF -> branch("if");
            case RANGE -> branch("range");
            case WITH -> branch("with");
            case TEMPLATE -> templateCall();
            default -> {
                backup();
                int position = peek().position();
                yield new Node.Action(position, pipeline("command", Kind.RIGHT_DELIMITER));
            }
        };
    }

    private Node jump(Token keyword) {
        String action = "{{" + keyword.text() + "}}";
        Token token = nextNonSpace();
        if (token.kind() != Kind.RIGHT_DELIMITER) {
            throw unexpected(token, action);
        }
        if (scope.rangeDepth == 0) {
            throw error(action + " outside {{range}}");
        }
        return new Node.Jump(keyword.position(), keyword.text());
    }

    private Node otherwise() {
        Token token = peekNonSpace();
        if (token.kind() != Kind.IF && token.kind() != Kind.WITH) {
            token = expect(Kind.RIGHT_DELIMITER, "else");
        }
        return new Node.Else(token.position());
    }

    private Node branch(String keyword) {
        int variables = scope.variables.size();
        Node.Pipe pipe = pipeline(keyword, Kind.RIGHT_DELIMITER);
        boolean loops = keyword.equals("range");
        scope.rangeDepth += loops ? 1 : 0;
        Items items = items();
        scope.rangeDepth -= loops ? 1 : 0;
        Node.Block otherwise = null;
        if (items.end instanceof Node.Else end) {
            Kind chained = peek().kind();
            if (keyword.equals("if") && chained == Kind.IF || keyword.equals("with") && chained == Kind.WITH) {
                next();
                otherwise = new Node.Block(end.position(), List.of(branch(keyword)));
            } else {
                Items rest = items();
                if (!(rest.end instanceof Node.End)) {
                    throw error("expected end; found " + rest.end);
                }
                otherwise = rest.block;
            }
        }
        scope.variables.subList(variables, scope.variables.size()).clear();
        return new Node.Branch(keyword, pipe.position(), pipe, items.block, otherwise);
    }

    private Node block() {
        String context = "block clause";
        Token token = nextNonSpace();
        String name = templateName(token, context);
        pipeline(context, Kind.RIGHT_DELIMITER);
        nested(name, context);
        return new Node.TemplateCall(token.position());
    }

    private Node templateCall() {
        String context = "template clause";
        Token token = nextNonSpace();
        templateName(token, context);
        if (nextNonSpace().kind() != Kind.RIGHT_DELIMITER) {
            backup();
            pipeline(context, Kind.RIGHT_DELIMITER);
        }
        return new Node.TemplateCall(token.position());
    }

    private String templateName(Token token, String context) {
        if (token.kind() != Kind.STRING && token.kind() != Kind.RAW_STRING) {
            throw unexpected(token, context);
        }
        return unquote(token);
    }

    private Node.Pipe pipeline(String context, Kind end) {
        int position = peekNonSpace().position();
        List<Node.Variable> declared = new ArrayList<>();
        boolean assigns = declarations(context, declared);
        List<Node.Command> commands = new ArrayList<>();
        while (true) {
            Token token = nextNonSpace();
            if (token.kind() == end) {
                requireCommands(commands, context);
                return new Node.Pipe(position, declared, assigns, commands);
            }
            switch (token.kind()) {
                case BOOL, CHAR_CONSTANT, COMPLEX, DOT, FIELD, IDENTIFIER, NUMBER, NIL, RAW_STRING, STRING, VARIABLE, LEFT_PAREN -> {
                    backup();
                    commands.add(command());
                }
                default -> throw unexpected(token, context);
            }
        }
    }

    /** Reads {@code $x :=}, {@code $x =} and range's {@code $i, $x :=}; returns whether it is an assignment. */
    private boolean declarations(String context, List<Node.Variable> declared) {
        while (true) {
            Token variable = peekNonSpace();
            if (variable.kind() != Kind.VARIABLE) {
                return false;
            }
            next();
            Token after = peek();
            Token operator = peekNonSpace();
            if (operator.kind() == Kind.ASSIGN || operator.kind() == Kind.DECLARE) {
                nextNonSpace();
                declare(variable, declared);
                return operator.kind() == Kind.ASSIGN;
            }
            if (operator.kind() != Kind.CHAR || !operator.text().equals(",")) {
                if (after.kind() == Kind.SPACE) {
                    backup3(variable, after);
                } else {
                    backup2(variable);
                }
                return false;
            }
            nextNonSpace();
            declare(variable, declared);
            if (!context.equals("range") || declared.size() >= 2) {
                throw error("too many declarations in " + context);
            }
            Kind following = peekNonSpace().kind();
            if (following != Kind.VARIABLE && following != Kind.RIGHT_DELIMITER && following != Kind.RIGHT_PAREN) {
                throw error("range can only initialize variables");
            }
        }
    }

    private void declare(Token variable, List<Node.Variable> declared) {
        declared.add(new Node.Variable(variable.position(), List.of(variable.text())));
        scope.variables.add(variable.text());
    }

    private void requireCommands(List<Node.Command> commands, String context) {
        if (commands.isEmpty()) {
            throw error("missing value for " + context);
        }
        for (int i = 1; i < commands.size(); i++) {
            switch (commands.get(i).arguments().getFirst()) {
                case Node.Bool _, Node.Dot _, Node.Nil _, Node.NumberText _, Node.StringText _ ->
                    throw error("non executable command in pipeline stage " + (i + 1));
                default -> { }
            }
        }
    }

    private Node.Command command() {
        int position = peekNonSpace().position();
        List<Node> arguments = new ArrayList<>();
        while (true) {
            peekNonSpace();
            Node operand = operand();
            if (operand != null) {
                arguments.add(operand);
            }
            Token token = next();
            if (token.kind() == Kind.SPACE) {
                continue;
            }
            if (token.kind() == Kind.RIGHT_DELIMITER || token.kind() == Kind.RIGHT_PAREN) {
                backup();
            } else if (token.kind() != Kind.PIPE) {
                throw unexpected(token, "operand");
            }
            break;
        }
        if (arguments.isEmpty()) {
            throw error("empty command");
        }
        return new Node.Command(position, arguments);
    }

    private Node operand() {
        Node term = term();
        if (term == null || peek().kind() != Kind.FIELD) {
            return term;
        }
        int position = peek().position();
        Deque<String> fields = new ArrayDeque<>();
        while (peek().kind() == Kind.FIELD) {
            fields.add(next().text().substring(1));
        }
        return switch (term) {
            case Node.Field field -> new Node.Field(position, joined(field.path(), fields));
            case Node.Variable variable -> new Node.Variable(position, joined(variable.path(), fields));
            case Node.Bool _, Node.StringText _, Node.NumberText _, Node.Nil _, Node.Dot _ ->
                throw error("unexpected . after term " + ByteText.quote(term.toString()));
            default -> new Node.Chain(position, term, List.copyOf(fields));
        };
    }

    private static List<String> joined(List<String> path, Deque<String> fields) {
        List<String> all = new ArrayList<>(path);
        all.addAll(fields);
        return all;
    }

    private Node term() {
        Token token = nextNonSpace();
        int position = token.position();
        switch (token.kind()) {
            case IDENTIFIER -> {
                if (!functions.contains(token.text())) {
                    throw error("function " + ByteText.quote(token.text()) + " not defined");
                }
                return new Node.Identifier(position, token.text());
            }
            case DOT -> {
                return new Node.Dot(position);
            }
            case NIL -> {
                return new Node.Nil(position);
            }
            case VARIABLE -> {
                if (!scope.variables.contains(token.text())) {
                    throw error("undefined variable " + ByteText.quote(token.text()));
                }
                return new Node.Variable(position, List.of(token.text()));
            }
            case FIELD -> {
                return new Node.Field(position, List.of(token.text().substring(1)));
            }
            case BOOL -> {
                return new Node.Bool(position, token.text().equals("true"));
            }
            case CHAR_CONSTANT, COMPLEX, NUMBER -> {
                try {
                    return Numbers.parse(token);
                } catch (NumberFormatException e) {
                    throw error(e.getMessage());
                }
            }
            case LEFT_PAREN -> {
                if (scope.depth >= MAX_DEPTH) {
                    throw error("max expression depth exceeded");
                }
                scope.depth++;
                Node.Pipe pipe = pipeline("parenthesized pipeline", Kind.RIGHT_PAREN);
                scope.depth--;
                return pipe;
            }
            case STRING, RAW_STRING -> {
                return new Node.StringText(position, token.text(), unquote(token));
            }
            default -> {
                backup();
                return null;
            }
        }
    }
}
