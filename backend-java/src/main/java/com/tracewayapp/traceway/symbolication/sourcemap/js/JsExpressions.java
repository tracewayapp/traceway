package com.tracewayapp.traceway.symbolication.sourcemap.js;

import com.tracewayapp.traceway.symbolication.sourcemap.js.Node.Kind;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;

/**
 * The expression half of the grammar. Function names of a bundle are only known when goja accepts it, so this follows
 * goja's parser step by step, including where that is stricter or looser than ECMAScript.
 */
abstract class JsExpressions extends JsLexer {
    /** Far beyond real code; the parser's thread has a stack for it. */
    private static final int MAX_DEPTH = 40_000;

    protected Scope scope = new Scope(null);
    protected final FunctionRanges ranges = new FunctionRanges();

    private int depth;
    /** Where error recovery last stopped, and how often it stopped there. */
    private int recoverAt = -1;
    private int recoverCount;

    JsExpressions(byte[] src) {
        super(src);
    }

    /** How many parameters a function declares, and whether the last one is a rest parameter. */
    record Parameters(int count, boolean hasRest) {}

    // ---- the statement half ---------------------------------------------------------------------------------

    /** Parses from {@code function} on. */
    abstract Node function(boolean declaration, boolean async, int start) throws JsSyntaxException;

    abstract Node classLiteral(boolean declaration) throws JsSyntaxException;

    abstract Parameters parameters() throws JsSyntaxException;

    /** @return where the body ends */
    abstract int functionBody(boolean async, boolean allowAwait, boolean allowYield) throws JsSyntaxException;

    // ---- helpers --------------------------------------------------------------------------------------------

    protected final void enter() throws JsSyntaxException {
        if (++depth > MAX_DEPTH) {
            throw new JsSyntaxException("nested too deeply");
        }
    }

    protected final void leave() {
        depth--;
    }

    private record Attempt(Mark mark, int ranges) {}

    private Attempt attempt() {
        return new Attempt(mark(), ranges.count());
    }

    private void startOver(Attempt attempt) throws JsSyntaxException {
        rewind(attempt.mark);
        ranges.truncate(attempt.ranges);
    }

    /** @return where the expected token starts */
    protected final int expect(Token wanted) throws JsSyntaxException {
        int at = idx;
        if (token != wanted) {
            unexpected();
        }
        next();
        return at;
    }

    protected final void unexpected() throws JsSyntaxException {
        error("Unexpected token " + token);
    }

    private Node bad() {
        return Node.of(Kind.BAD, idx);
    }

    /** Skips to where a statement may start, as goja does to go on after an error. */
    protected final void skipToStatement() throws JsSyntaxException {
        while (true) {
            switch (token) {
                case BREAK, CONTINUE, FOR, IF, RETURN, SWITCH, VAR, DO, TRY, WITH, WHILE, THROW, CATCH, FINALLY -> {
                    if (idx == recoverAt && recoverCount < 10) {
                        recoverCount++;
                        return;
                    }
                    if (idx > recoverAt) {
                        recoverAt = idx;
                        recoverCount = 0;
                        return;
                    }
                }
                case EOF -> {
                    return;
                }
                default -> { }
            }
            next();
        }
    }

    @Override
    protected final boolean isBindingName(Token name) {
        return switch (name) {
            case IDENTIFIER -> true;
            case AWAIT -> !scope.allowAwait;
            case YIELD -> !scope.allowYield;
            default -> name.isUnreserved();
        };
    }

    protected final void bindingNameToIdentifier() {
        if (isBindingName(token)) {
            token = Token.IDENTIFIER;
        }
    }

    protected final Node identifier() throws JsSyntaxException {
        Node name = Node.identifier(nameEnd(), value());
        next();
        return name;
    }

    /** Runs with {@code yield} and {@code await} as operators or names, then puts both back as goja does. */
    @FunctionalInterface
    protected interface Part<T> {
        T parse() throws JsSyntaxException;
    }

    protected final <T> T withYieldAndAwait(boolean yield, boolean await, Part<T> part) throws JsSyntaxException {
        Scope current = scope;
        boolean allowYield = current.allowYield;
        boolean allowAwait = current.allowAwait;
        current.allowYield = yield;
        current.allowAwait = await;
        T result = part.parse();
        current.allowYield = allowYield;
        current.allowAwait = allowAwait;
        return result;
    }

    private <T> T allowingIn(Part<T> part) throws JsSyntaxException {
        Scope current = scope;
        boolean allowIn = current.allowIn;
        current.allowIn = true;
        T result = part.parse();
        current.allowIn = allowIn;
        return result;
    }

    // ---- primary expressions --------------------------------------------------------------------------------

    private Node primary() throws JsSyntaxException {
        int at = idx;
        int end = literalEnd();
        switch (token) {
            case IDENTIFIER -> {
                return identifier();
            }
            case NULL, BOOLEAN, STRING -> {
                next();
                return Node.of(Kind.OTHER, end);
            }
            case NUMBER -> {
                boolean valid = JsText.isNumber(literal());
                next();
                if (!valid) {
                    error("Illegal numeric literal");
                }
                return Node.of(Kind.OTHER, end);
            }
            case SLASH, QUOTIENT_ASSIGN -> {
                return Node.of(Kind.OTHER, scanRegExp());
            }
            case LEFT_BRACE -> {
                return object();
            }
            case LEFT_BRACKET -> {
                return array();
            }
            case LEFT_PARENTHESIS -> {
                return parenthesised();
            }
            case BACKTICK -> {
                return template(false);
            }
            case THIS -> {
                next();
                return Node.of(Kind.OTHER, at + "this".length());
            }
            case SUPER -> {
                return superProperty();
            }
            case ASYNC -> {
                if (peek() == Token.FUNCTION) {
                    next();
                    return function(false, true, at);
                }
            }
            case FUNCTION -> {
                return function(false, false, at);
            }
            case CLASS -> {
                return classLiteral(false);
            }
            default -> { }
        }
        if (isBindingName(token)) {
            return identifier();
        }
        unexpected();
        skipToStatement();
        return bad();
    }

    private Node superProperty() throws JsSyntaxException {
        next();
        switch (token) {
            case PERIOD -> {
                next();
                if (token.isName()) {
                    int end = nameEnd();
                    next();
                    return Node.of(Kind.MEMBER, end);
                }
                expect(Token.IDENTIFIER);
            }
            case LEFT_BRACKET -> {
                return bracketMember();
            }
            case LEFT_PARENTHESIS -> {
                return Node.of(Kind.CALL, arguments().end);
            }
            default -> error("'super' keyword unexpected here");
        }
        skipToStatement();
        return bad();
    }

    private Node parenthesised() throws JsSyntaxException {
        expect(Token.LEFT_PARENTHESIS);
        List<Node> list = new ArrayList<>(1);
        while (list.isEmpty() ? token != Token.RIGHT_PARENTHESIS : token == Token.COMMA) {
            if (!list.isEmpty()) {
                next();
                if (token == Token.RIGHT_PARENTHESIS) {
                    unexpected();
                    break;
                }
            }
            if (token == Token.ELLIPSIS) {
                unexpected();
                next();
                list.add(Node.of(Kind.BAD, assignment().end()));
            } else {
                list.add(assignment());
            }
        }
        expect(Token.RIGHT_PARENTHESIS);
        if (list.isEmpty()) {
            error("Unexpected token )");
            return bad();
        }
        return list.size() == 1 && !hasErrors() ? list.getFirst()
                : Node.list(Kind.SEQUENCE, list.getLast().end(), list);
    }

    private Node array() throws JsSyntaxException {
        expect(Token.LEFT_BRACKET);
        List<Node> items = new ArrayList<>();
        while (token != Token.RIGHT_BRACKET && token != Token.EOF) {
            if (token == Token.COMMA) {
                next();
                items.add(null);
                continue;
            }
            items.add(spreadOrAssignment());
            if (token != Token.RIGHT_BRACKET) {
                expect(Token.COMMA);
            }
        }
        return Node.list(Kind.ARRAY, expect(Token.RIGHT_BRACKET) + 1, items);
    }

    private Node spreadOrAssignment() throws JsSyntaxException {
        if (token != Token.ELLIPSIS) {
            return assignment();
        }
        next();
        Node value = assignment();
        return Node.with(Kind.SPREAD, value.end(), value);
    }

    private Node object() throws JsSyntaxException {
        expect(Token.LEFT_BRACE);
        List<Node> properties = new ArrayList<>();
        while (token != Token.RIGHT_BRACE && token != Token.EOF) {
            Node property = property();
            if (property != null) {
                properties.add(property);
            }
            if (token == Token.RIGHT_BRACE) {
                break;
            }
            expect(Token.COMMA);
        }
        return Node.list(Kind.OBJECT, expect(Token.RIGHT_BRACE) + 1, properties);
    }

    /** Each kind of accessor and method, which differ in the parameters they may have. */
    enum MethodKind { GETTER, SETTER, METHOD }

    /**
     * @param token the token of the key, {@link Token#ILLEGAL} for a computed one
     * @param end where the key ends, for a shorthand property
     */
    record Key(Token token, String text, int end) {
        boolean computed() {
            return token == Token.ILLEGAL;
        }

        boolean isPrivate() {
            return token == Token.PRIVATE_IDENTIFIER;
        }
    }

    /** @return the key, or null after an error */
    protected final Key propertyKey() throws JsSyntaxException {
        if (token == Token.LEFT_BRACKET) {
            next();
            assignment();
            expect(Token.RIGHT_BRACKET);
            return new Key(Token.ILLEGAL, "", 0);
        }
        Token found = token;
        boolean named = found.isName() || found == Token.PRIVATE_IDENTIFIER;
        String text = named || found == Token.STRING ? value() : "";
        int end = named ? nameEnd() : literalEnd();
        boolean validNumber = found == Token.NUMBER && JsText.isNumber(literal());
        next();
        if (named || validNumber || found == Token.STRING) {
            return new Key(found, text, end);
        }
        error("Unexpected token " + found);
        return null;
    }

    private Node property() throws JsSyntaxException {
        if (token == Token.ELLIPSIS) {
            return spreadOrAssignment();
        }
        int start = idx;
        boolean generator = token == Token.MULTIPLY;
        if (generator) {
            next();
        }
        boolean getter = literalIs("get");
        boolean setter = literalIs("set");
        Key key = propertyKey();
        if (key == null) {
            return null;
        }
        if (!key.isPrivate()) {
            if (generator || token == Token.LEFT_PARENTHESIS) {
                return Node.of(Kind.METHOD, method(start, MethodKind.METHOD, generator, false));
            }
            if (token == Token.COMMA || token == Token.RIGHT_BRACE || token == Token.ASSIGN) {
                if (isBindingName(key.token)) {
                    return shorthand(key);
                }
                unexpected();
            } else if ((getter || setter || key.token == Token.ASYNC) && token != Token.COLON) {
                boolean async = key.token == Token.ASYNC;
                if (propertyKey() == null) {
                    return null;
                }
                MethodKind kind = async ? MethodKind.METHOD : getter ? MethodKind.GETTER : MethodKind.SETTER;
                return Node.of(Kind.METHOD, method(start, kind, false, async));
            }
        }
        expect(Token.COLON);
        Node value = assignment();
        return Node.with(Kind.PROPERTY, value.end(), value);
    }

    /** The {@code = value} is only valid when the literal turns out to be a pattern, which goja does not check. */
    private Node shorthand(Key key) throws JsSyntaxException {
        if (token != Token.ASSIGN) {
            return Node.of(Kind.SHORTHAND, key.end);
        }
        next();
        return Node.of(Kind.SHORTHAND, assignment().end());
    }

    /**
     * Parses from the parameters on.
     *
     * @param start where the method starts, its modifiers included
     * @return where the body ends
     */
    protected final int method(int start, MethodKind kind, boolean generator, boolean async) throws JsSyntaxException {
        return withYieldAndAwait(generator, async, () -> {
            Parameters parameters = parameters();
            if (kind == MethodKind.GETTER && (parameters.count > 0 || parameters.hasRest)) {
                error("Getter must not have any formal parameters.");
            }
            if (kind == MethodKind.SETTER && (parameters.count != 1 || parameters.hasRest)) {
                error("Setter must have exactly one formal parameter.");
            }
            int end = functionBody(async, async, generator);
            ranges.add(start, end, start);
            return end;
        });
    }

    private Node template(boolean tagged) throws JsSyntaxException {
        while (true) {
            boolean finished = scanTemplateCharacters(tagged);
            int end = position();
            next();
            if (finished) {
                return Node.of(Kind.OTHER, end);
            }
            expression();
            if (token != Token.RIGHT_BRACE) {
                unexpected();
            }
        }
    }

    // ---- calls and members ----------------------------------------------------------------------------------

    /** @param end where the closing parenthesis ends */
    private record Arguments(int end, boolean empty) {}

    private Arguments arguments() throws JsSyntaxException {
        expect(Token.LEFT_PARENTHESIS);
        boolean empty = token == Token.RIGHT_PARENTHESIS;
        while (token != Token.RIGHT_PARENTHESIS) {
            spreadOrAssignment();
            if (token != Token.COMMA) {
                break;
            }
            next();
        }
        return new Arguments(expect(Token.RIGHT_PARENTHESIS) + 1, empty);
    }

    /** Parses the name after a dot, which is the current token. */
    private Node dotMember() throws JsSyntaxException {
        next();
        if (token == Token.PRIVATE_IDENTIFIER || token.isName()) {
            int end = nameEnd();
            next();
            return Node.of(Kind.MEMBER, end);
        }
        expect(Token.IDENTIFIER);
        skipToStatement();
        return bad();
    }

    private Node bracketMember() throws JsSyntaxException {
        expect(Token.LEFT_BRACKET);
        expression();
        return Node.of(Kind.MEMBER, expect(Token.RIGHT_BRACKET) + 1);
    }

    private Node newExpression() throws JsSyntaxException {
        enter();
        expect(Token.NEW);
        if (token == Token.PERIOD) {
            next();
            if (literalIs("target")) {
                Node target = identifier();
                leave();
                return Node.of(Kind.OTHER, target.end());
            }
            error("Unexpected identifier");
        }
        Node callee = newOrPrimary();
        while (true) {
            switch (token) {
                case PERIOD -> callee = dotMember();
                case LEFT_BRACKET -> callee = bracketMember();
                case BACKTICK -> callee = template(true);
                default -> {
                    leave();
                    if (callee.is(Kind.BAD)) {
                        return callee;
                    }
                    if (token != Token.LEFT_PARENTHESIS) {
                        return Node.of(Kind.OTHER, callee.end());
                    }
                    Arguments arguments = arguments();
                    // goja takes empty parentheses for none.
                    return Node.of(Kind.OTHER, arguments.empty ? callee.end() : arguments.end);
                }
            }
        }
    }

    private Node newOrPrimary() throws JsSyntaxException {
        return token == Token.NEW ? newExpression() : primary();
    }

    protected final Node leftHandSideAllowingCall() throws JsSyntaxException {
        return allowingIn(() -> {
            Node left = newOrPrimary();
            boolean optionalChain = false;
            while (true) {
                switch (token) {
                    case PERIOD -> left = dotMember();
                    case LEFT_BRACKET -> left = bracketMember();
                    case LEFT_PARENTHESIS -> left = Node.of(Kind.CALL, arguments().end);
                    case BACKTICK -> {
                        if (optionalChain) {
                            error("Invalid template literal on optional chain");
                            skipToStatement();
                            return bad();
                        }
                        left = template(true);
                    }
                    case QUESTION_DOT -> {
                        optionalChain = true;
                        switch (peek()) {
                            case LEFT_BRACKET, LEFT_PARENTHESIS, BACKTICK -> next();
                            default -> left = dotMember();
                        }
                    }
                    default -> {
                        return optionalChain ? Node.of(Kind.OTHER, left.end()) : left;
                    }
                }
            }
        });
    }

    // ---- operators ------------------------------------------------------------------------------------------

    private Node update() throws JsSyntaxException {
        if (token == Token.INCREMENT || token == Token.DECREMENT) {
            next();
            Node operand = unary();
            return operand.isSimpleTarget() ? Node.of(Kind.INCREMENT, operand.end()) : invalidTarget();
        }
        Node operand = leftHandSideAllowingCall();
        if (token != Token.INCREMENT && token != Token.DECREMENT || implicitSemicolon) {
            return operand;
        }
        next();
        return operand.isSimpleTarget() ? Node.of(Kind.INCREMENT, operand.end() + 2) : invalidTarget();
    }

    private Node invalidTarget() throws JsSyntaxException {
        error("Invalid left-hand side in assignment");
        skipToStatement();
        return bad();
    }

    private Node unary() throws JsSyntaxException {
        enter();
        Node result = unaryOperation();
        leave();
        return result;
    }

    private Node unaryOperation() throws JsSyntaxException {
        switch (token) {
            case PLUS, MINUS, NOT, BITWISE_NOT, DELETE, VOID, TYPEOF -> {
                next();
                return Node.of(Kind.UNARY, unary().end());
            }
            case AWAIT -> {
                if (scope.allowAwait) {
                    next();
                    if (!scope.inAsync) {
                        error("Unexpected token await");
                        return bad();
                    }
                    if (scope.inParameters) {
                        error("Illegal await-expression in formal parameters of async function");
                    }
                    return Node.of(Kind.OTHER, unary().end());
                }
            }
            default -> { }
        }
        return update();
    }

    private Node exponentiation() throws JsSyntaxException {
        boolean parenthesis = token == Token.LEFT_PARENTHESIS;
        Node left = unary();
        if (token == Token.EXPONENT && !parenthesis && left.is(Kind.UNARY)) {
            error("Unary operator used immediately before exponentiation expression.");
        }
        while (token == Token.EXPONENT) {
            next();
            enter();
            left = Node.of(Kind.OTHER, exponentiation().end());
            leave();
        }
        return left;
    }

    /** The binary operators whose levels goja parses with a loop, loosest first. */
    private enum Level {
        BITWISE_OR(Token.OR),
        BITWISE_XOR(Token.EXCLUSIVE_OR),
        BITWISE_AND(Token.AND),
        EQUALITY(Token.EQUAL, Token.NOT_EQUAL, Token.STRICT_EQUAL, Token.STRICT_NOT_EQUAL),
        RELATIONAL,
        SHIFT(Token.SHIFT_LEFT, Token.SHIFT_RIGHT, Token.UNSIGNED_SHIFT_RIGHT),
        ADDITIVE(Token.PLUS, Token.MINUS),
        MULTIPLICATIVE(Token.MULTIPLY, Token.SLASH, Token.REMAINDER),
        EXPONENTIATION;

        private static final Level[] ALL = values();

        private final EnumSet<Token> operators = EnumSet.noneOf(Token.class);

        Level(Token... operators) {
            this.operators.addAll(List.of(operators));
        }

        Level tighter() {
            return ALL[ordinal() + 1];
        }
    }

    private Node binary(Level level) throws JsSyntaxException {
        if (level == Level.RELATIONAL) {
            return relational();
        }
        if (level == Level.EXPONENTIATION) {
            return exponentiation();
        }
        Node left = binary(level.tighter());
        while (level.operators.contains(token)) {
            next();
            left = Node.of(Kind.OTHER, binary(level.tighter()).end());
        }
        return left;
    }

    private Node relational() throws JsSyntaxException {
        if (scope.allowIn && token == Token.PRIVATE_IDENTIFIER) {
            int end = nameEnd();
            next();
            if (token != Token.IN) {
                return Node.of(Kind.OTHER, end);
            }
            next();
            return Node.of(Kind.OTHER, binary(Level.SHIFT).end());
        }
        Node left = binary(Level.SHIFT);
        boolean compares = switch (token) {
            case LESS, LESS_OR_EQUAL, GREATER, GREATER_OR_EQUAL, INSTANCEOF -> true;
            case IN -> scope.allowIn;
            default -> false;
        };
        if (!compares) {
            return left;
        }
        return allowingIn(() -> {
            next();
            enter();
            Node right = relational();
            leave();
            return Node.of(Kind.OTHER, right.end());
        });
    }

    private Node logicalAnd() throws JsSyntaxException {
        Node left = binary(Level.BITWISE_OR);
        while (token == Token.LOGICAL_AND) {
            next();
            left = Node.of(Kind.LOGICAL_AND, binary(Level.BITWISE_OR).end());
        }
        return left;
    }

    private Node logicalOr() throws JsSyntaxException {
        boolean parenthesis = token == Token.LEFT_PARENTHESIS;
        Node left = logicalAnd();
        boolean coalesces = token != Token.LOGICAL_OR && (parenthesis || !left.is(Kind.LOGICAL_AND));
        Token operator = coalesces ? Token.COALESCE : Token.LOGICAL_OR;
        while (token == operator) {
            next();
            boolean parenthesised = token == Token.LEFT_PARENTHESIS;
            Node right = logicalAnd();
            if (coalesces && !parenthesised && right.is(Kind.LOGICAL_AND)) {
                return mixedOperators(left);
            }
            left = Node.of(Kind.OTHER, right.end());
        }
        return token == Token.LOGICAL_OR || token == Token.COALESCE ? mixedOperators(left) : left;
    }

    private Node mixedOperators(Node left) throws JsSyntaxException {
        error("Logical expressions and coalesce expressions cannot be mixed. Wrap either by parentheses");
        return left;
    }

    private Node conditional() throws JsSyntaxException {
        Node test = logicalOr();
        if (token != Token.QUESTION_MARK) {
            return test;
        }
        next();
        allowingIn(this::assignment);
        expect(Token.COLON);
        return Node.of(Kind.OTHER, assignment().end());
    }

    // ---- assignments and arrow functions --------------------------------------------------------------------

    protected final Node expression() throws JsSyntaxException {
        Node first = assignment();
        if (token != Token.COMMA) {
            return first;
        }
        Node last = first;
        while (token == Token.COMMA) {
            next();
            last = assignment();
        }
        return Node.of(Kind.OTHER, last.end());
    }

    protected final Node assignment() throws JsSyntaxException {
        enter();
        Node result = assignmentOrArrow();
        leave();
        return result;
    }

    private Node assignmentOrArrow() throws JsSyntaxException {
        int start = idx;
        Attempt attempt = null;
        boolean async = false;
        switch (token) {
            case LEFT_PARENTHESIS -> attempt = attempt();
            case ASYNC -> {
                Token following = peek();
                if (isBindingName(following)) {
                    next();
                    return singleArgumentAsyncArrow(start);
                }
                if (following == Token.LEFT_PARENTHESIS) {
                    attempt = attempt();
                    async = true;
                }
            }
            case YIELD -> {
                if (scope.allowYield) {
                    return yieldExpression();
                }
                bindingNameToIdentifier();
            }
            default -> bindingNameToIdentifier();
        }
        boolean parenthesis = attempt != null && !async;
        Node left = conditional();
        if (token == Token.ARROW) {
            return arrow(start, left, attempt, async);
        }
        if (attempt != null) {
            keep();
        }
        return switch (token) {
            case ASSIGN -> plainAssignment(left, parenthesis);
            case COMPOUND_ASSIGN, QUOTIENT_ASSIGN -> compoundAssignment(left);
            default -> left;
        };
    }

    private Node plainAssignment(Node left, boolean parenthesis) throws JsSyntaxException {
        next();
        Node target = left;
        if (left.is(Kind.ARRAY) && !parenthesis) {
            target = arrayPattern(left, false);
        } else if (left.is(Kind.OBJECT) && !parenthesis) {
            target = objectPattern(left, false);
        } else if (!left.isSimpleTarget()) {
            return invalidTarget();
        }
        return Node.with(Kind.ASSIGN, assignment().end(), target);
    }

    private Node compoundAssignment(Node left) throws JsSyntaxException {
        next();
        return left.isSimpleTarget() ? Node.of(Kind.COMPOUND_ASSIGN, assignment().end()) : invalidTarget();
    }

    private Node arrow(int start, Node left, Attempt attempt, boolean async) throws JsSyntaxException {
        if (left.is(Kind.IDENTIFIER)) {
            if (attempt != null) {
                keep();
            }
            return arrowFunction(start, async);
        }
        if (attempt != null && !async) {
            if (left.is(Kind.SEQUENCE) && !hasErrors()) {
                keep();
                checkArrowParameters(left.items());
            } else {
                startOver(attempt);
                keep();
                parameters();
            }
            return arrowFunction(start, false);
        }
        if (async && left.is(Kind.CALL)) {
            startOver(attempt);
            keep();
            return withYieldAndAwait(scope.allowYield, true, () -> {
                next();
                parameters();
                return arrowFunction(start, true);
            });
        }
        if (attempt != null) {
            keep();
        }
        error("Malformed arrow function parameter list");
        return Node.of(Kind.BAD, left.end());
    }

    private Node singleArgumentAsyncArrow(int start) throws JsSyntaxException {
        return withYieldAndAwait(scope.allowYield, true, () -> {
            bindingNameToIdentifier();
            if (token != Token.IDENTIFIER) {
                unexpected();
                next();
                return bad();
            }
            next();
            return arrowFunction(start, true);
        });
    }

    private Node arrowFunction(int start, boolean async) throws JsSyntaxException {
        expect(Token.ARROW);
        int end = token == Token.LEFT_BRACE ? functionBody(async, async, false) : arrowExpressionBody(async);
        ranges.add(start, end, start);
        return Node.of(Kind.OTHER, end);
    }

    private int arrowExpressionBody(boolean async) throws JsSyntaxException {
        Scope current = scope;
        if (async == current.inAsync && async == current.allowAwait) {
            return assignment().end();
        }
        boolean inAsync = current.inAsync;
        current.inAsync = async;
        int end = withYieldAndAwait(false, async, () -> assignment().end());
        current.inAsync = inAsync;
        return end;
    }

    private Node yieldExpression() throws JsSyntaxException {
        int at = expect(Token.YIELD);
        int end = at + "yield".length();
        if (scope.inParameters) {
            error("Yield expression not allowed in formal parameter");
        }
        if (!implicitSemicolon && token == Token.MULTIPLY) {
            next();
        }
        if (implicitSemicolon || token == Token.SEMICOLON || token == Token.RIGHT_BRACE || token == Token.EOF) {
            return Node.of(Kind.OTHER, end);
        }
        Attempt attempt = attempt();
        Node argument = assignment();
        if (argument.is(Kind.BAD)) {
            startOver(attempt);
        } else {
            end = argument.end();
        }
        keep();
        return Node.of(Kind.OTHER, end);
    }

    // ---- patterns -------------------------------------------------------------------------------------------

    protected final Node bindingTarget() throws JsSyntaxException {
        bindingNameToIdentifier();
        switch (token) {
            case IDENTIFIER -> {
                return identifier();
            }
            case LEFT_BRACKET -> {
                return arrayPattern(array(), true);
            }
            case LEFT_BRACE -> {
                return objectPattern(object(), true);
            }
            default -> {
                expect(Token.IDENTIFIER);
                skipToStatement();
                return bad();
            }
        }
    }

    private void checkArrowParameters(List<Node> list) throws JsSyntaxException {
        for (Node item : list) {
            // A spread is an error of its own in parentheses, so none reaches this point.
            toBindingElement(item);
        }
    }

    private Node invalidPattern(Node literal) throws JsSyntaxException {
        error("Invalid destructuring target");
        return Node.of(Kind.BAD, literal.end());
    }

    /** @param binding whether the pattern declares names, or assigns to anything assignable */
    protected final Node arrayPattern(Node literal, boolean binding) throws JsSyntaxException {
        List<Node> elements = new ArrayList<>(literal.items().size());
        Node rest = null;
        for (int i = 0; i < literal.items().size(); i++) {
            Node item = literal.items().get(i);
            if (item == null || !item.is(Kind.SPREAD)) {
                elements.add(toAssignmentElement(item));
                continue;
            }
            if (i != literal.items().size() - 1) {
                return invalidPattern(literal);
            }
            checkNoComma(item.left().end(), literal.end() - 1);
            rest = binding ? toBindingTarget(item.left()) : toAssignmentTarget(item.left());
        }
        return new Node(Kind.ARRAY_PATTERN, literal.end(), rest, elements, null);
    }

    private void checkNoComma(int from, int to) throws JsSyntaxException {
        if (from > to) {
            // goja slices the source with these positions and panics.
            throw new JsSyntaxException("invalid rest element");
        }
        for (int i = from; i < to; i++) {
            if (src[i] == ',') {
                error("Comma is not allowed here");
                return;
            }
        }
    }

    protected final Node objectPattern(Node literal, boolean binding) throws JsSyntaxException {
        List<Node> properties = new ArrayList<>(literal.items().size());
        Node rest = null;
        for (int i = 0; i < literal.items().size(); i++) {
            Node property = literal.items().get(i);
            switch (property.kind()) {
                case PROPERTY -> {
                    Node value = binding ? toBindingElement(property.left()) : toAssignmentElement(property.left());
                    properties.add(Node.with(Kind.PROPERTY, property.end(), value));
                }
                case SHORTHAND -> properties.add(property);
                case SPREAD -> {
                    if (i != literal.items().size() - 1) {
                        return invalidPattern(literal);
                    }
                    rest = binding ? toBindingRest(property.left()) : property.left();
                }
                default -> {
                    return invalidPattern(literal);
                }
            }
        }
        return new Node(Kind.OBJECT_PATTERN, literal.end(), rest, properties, null);
    }

    private Node toAssignmentElement(Node element) throws JsSyntaxException {
        if (element == null) {
            return null;
        }
        return switch (element.kind()) {
            case ASSIGN -> Node.with(Kind.ASSIGN, element.end(), toAssignmentTarget(element.left()));
            case COMPOUND_ASSIGN -> invalidPattern(element);
            default -> toAssignmentTarget(element);
        };
    }

    private Node toBindingElement(Node element) throws JsSyntaxException {
        return switch (element.kind()) {
            case ASSIGN -> Node.with(Kind.ASSIGN, element.end(), toBindingTarget(element.left()));
            case COMPOUND_ASSIGN -> invalidPattern(element);
            default -> toBindingTarget(element);
        };
    }

    private Node toAssignmentTarget(Node target) throws JsSyntaxException {
        return switch (target.kind()) {
            case ARRAY -> arrayPattern(target, false);
            case OBJECT -> objectPattern(target, false);
            case ARRAY_PATTERN, OBJECT_PATTERN, IDENTIFIER, MEMBER -> target;
            default -> invalidPattern(target);
        };
    }

    protected final Node toBindingTarget(Node target) throws JsSyntaxException {
        if (target == null) {
            return null;
        }
        return switch (target.kind()) {
            case ARRAY -> arrayPattern(target, true);
            case OBJECT -> objectPattern(target, true);
            case ARRAY_PATTERN -> toBindingArray(target);
            case OBJECT_PATTERN -> toBindingObject(target);
            case IDENTIFIER -> scope.allowAwait && target.name().equals("await") ? invalidPattern(target) : target;
            default -> invalidPattern(target);
        };
    }

    private Node toBindingArray(Node pattern) throws JsSyntaxException {
        for (Node element : pattern.items()) {
            toBindingTarget(element);
        }
        toBindingTarget(pattern.left());
        return pattern;
    }

    private Node toBindingObject(Node pattern) throws JsSyntaxException {
        for (Node property : pattern.items()) {
            if (property.is(Kind.PROPERTY)) {
                toBindingElement(property.left());
            }
        }
        if (pattern.left() != null) {
            toBindingRest(pattern.left());
        }
        return pattern;
    }

    private Node toBindingRest(Node rest) throws JsSyntaxException {
        return rest.is(Kind.IDENTIFIER) ? rest : invalidPattern(rest);
    }
}
