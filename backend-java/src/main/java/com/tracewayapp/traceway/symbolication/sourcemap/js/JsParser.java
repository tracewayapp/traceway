package com.tracewayapp.traceway.symbolication.sourcemap.js;

import com.tracewayapp.traceway.symbolication.sourcemap.js.Node.Kind;

import java.util.ArrayList;
import java.util.List;

/** The statement half of the grammar: programs, functions and classes. */
final class JsParser extends JsExpressions {
    JsParser(byte[] src) {
        super(src);
    }

    /** The functions and classes of a script. */
    static FunctionRanges parse(byte[] src) throws JsSyntaxException {
        JsParser parser = new JsParser(src);
        parser.next();
        while (parser.token != Token.EOF) {
            parser.scope.allowLet = true;
            parser.statement();
        }
        return parser.ranges;
    }

    // ---- statements -----------------------------------------------------------------------------------------

    private void statement() throws JsSyntaxException {
        enter();
        if (!keywordStatement()) {
            expressionStatement();
        }
        leave();
    }

    /** Parses the statement the current token introduces; false when it can only be an expression. */
    private boolean keywordStatement() throws JsSyntaxException {
        switch (token) {
            case EOF -> unexpected();
            case SEMICOLON -> next();
            case LEFT_BRACE -> block();
            case IF -> ifStatement();
            case DO -> doWhileStatement();
            case WHILE -> whileStatement();
            case FOR -> forStatement();
            case BREAK -> branchStatement(true);
            case CONTINUE -> branchStatement(false);
            case DEBUGGER -> {
                next();
                semicolon();
            }
            case WITH -> withStatement();
            case VAR -> {
                next();
                requireInitializers(declarations());
                semicolon();
            }
            case LET -> {
                Token following = peek();
                boolean declares = following == Token.LEFT_BRACKET
                        || scope.allowLet && (following.isName() || following == Token.LEFT_BRACE);
                if (!declares) {
                    insertSemicolon = true;
                    return false;
                }
                lexicalDeclaration();
            }
            case CONST -> lexicalDeclaration();
            case ASYNC -> {
                if (peek() != Token.FUNCTION) {
                    return false;
                }
                int start = idx;
                next();
                function(true, true, start);
            }
            case FUNCTION -> function(true, false, idx);
            case CLASS -> classLiteral(true);
            case SWITCH -> switchStatement();
            case RETURN -> returnStatement();
            case THROW -> throwStatement();
            case TRY -> tryStatement();
            default -> {
                return false;
            }
        }
        return true;
    }

    private void expressionStatement() throws JsSyntaxException {
        Node expression = expression();
        if (!expression.is(Kind.IDENTIFIER) || token != Token.COLON) {
            optionalSemicolon();
            return;
        }
        next();
        if (scope.labels.contains(expression.name())) {
            error("Label already exists");
        }
        scope.labels.add(expression.name());
        scope.allowLet = false;
        statement();
        scope.labels.removeLast();
    }

    private void optionalSemicolon() throws JsSyntaxException {
        if (token == Token.SEMICOLON) {
            next();
        } else if (implicitSemicolon) {
            implicitSemicolon = false;
        } else if (token != Token.EOF && token != Token.RIGHT_BRACE) {
            expect(Token.SEMICOLON);
        }
    }

    private void semicolon() throws JsSyntaxException {
        if (token == Token.RIGHT_PARENTHESIS || token == Token.RIGHT_BRACE) {
            return;
        }
        if (implicitSemicolon) {
            implicitSemicolon = false;
        } else {
            expect(Token.SEMICOLON);
        }
    }

    /** @return where the block ends */
    private int block() throws JsSyntaxException {
        expect(Token.LEFT_BRACE);
        while (token != Token.RIGHT_BRACE && token != Token.EOF) {
            scope.allowLet = true;
            statement();
        }
        return expect(Token.RIGHT_BRACE) + 1;
    }

    private void nestedStatement() throws JsSyntaxException {
        scope.allowLet = false;
        statement();
    }

    private void blockOrStatement() throws JsSyntaxException {
        if (token == Token.LEFT_BRACE) {
            block();
        } else {
            nestedStatement();
        }
    }

    private void condition() throws JsSyntaxException {
        expect(Token.LEFT_PARENTHESIS);
        expression();
        expect(Token.RIGHT_PARENTHESIS);
    }

    private void ifStatement() throws JsSyntaxException {
        next();
        condition();
        blockOrStatement();
        if (token == Token.ELSE) {
            next();
            nestedStatement();
        }
    }

    private void withStatement() throws JsSyntaxException {
        next();
        condition();
        nestedStatement();
    }

    private void whileStatement() throws JsSyntaxException {
        next();
        condition();
        loopBody();
    }

    private void doWhileStatement() throws JsSyntaxException {
        boolean inIteration = scope.inIteration;
        scope.inIteration = true;
        next();
        blockOrStatement();
        expect(Token.WHILE);
        condition();
        if (token == Token.SEMICOLON) {
            next();
        }
        scope.inIteration = inIteration;
    }

    private void loopBody() throws JsSyntaxException {
        boolean inIteration = scope.inIteration;
        scope.inIteration = true;
        nestedStatement();
        scope.inIteration = inIteration;
    }

    private void switchStatement() throws JsSyntaxException {
        next();
        condition();
        expect(Token.LEFT_BRACE);
        boolean inSwitch = scope.inSwitch;
        scope.inSwitch = true;
        boolean hasDefault = false;
        while (token != Token.EOF) {
            if (token == Token.RIGHT_BRACE) {
                next();
                break;
            }
            boolean isDefault = token == Token.DEFAULT;
            clause(isDefault);
            if (isDefault && hasDefault) {
                error("Already saw a default in switch");
            }
            hasDefault |= isDefault;
        }
        scope.inSwitch = inSwitch;
    }

    private void clause(boolean isDefault) throws JsSyntaxException {
        if (isDefault) {
            next();
        } else {
            expect(Token.CASE);
            expression();
        }
        expect(Token.COLON);
        while (token != Token.EOF && token != Token.RIGHT_BRACE && token != Token.CASE && token != Token.DEFAULT) {
            scope.allowLet = true;
            statement();
        }
    }

    private void returnStatement() throws JsSyntaxException {
        next();
        if (!scope.inFunction) {
            error("Illegal return statement");
            skipToStatement();
            return;
        }
        if (!implicitSemicolon && token != Token.SEMICOLON && token != Token.RIGHT_BRACE && token != Token.EOF) {
            expression();
        }
        semicolon();
    }

    private void throwStatement() throws JsSyntaxException {
        next();
        if (implicitSemicolon) {
            error("Illegal newline after throw");
            skipToStatement();
            return;
        }
        expression();
        semicolon();
    }

    private void tryStatement() throws JsSyntaxException {
        next();
        block();
        boolean complete = false;
        if (token == Token.CATCH) {
            next();
            if (token == Token.LEFT_PARENTHESIS) {
                next();
                bindingTarget();
                expect(Token.RIGHT_PARENTHESIS);
            }
            block();
            complete = true;
        }
        if (token == Token.FINALLY) {
            next();
            block();
            complete = true;
        }
        if (!complete) {
            error("Missing catch or finally after try");
        }
    }

    private void branchStatement(boolean isBreak) throws JsSyntaxException {
        next();
        boolean ends = implicitSemicolon;
        if (token == Token.SEMICOLON) {
            ends = true;
            next();
        }
        boolean allowed = scope.inIteration || isBreak && scope.inSwitch;
        if (ends || token == Token.RIGHT_BRACE) {
            implicitSemicolon = false;
            if (!allowed) {
                illegalBranch();
            }
            return;
        }
        bindingNameToIdentifier();
        if (token != Token.IDENTIFIER) {
            expect(Token.IDENTIFIER);
            illegalBranch();
            return;
        }
        String label = value();
        next();
        if (!scope.hasLabel(label)) {
            error("Undefined label");
        } else if (!isBreak && !scope.inIteration) {
            illegalBranch();
        } else {
            semicolon();
        }
    }

    private void illegalBranch() throws JsSyntaxException {
        error("Illegal break or continue statement");
        skipToStatement();
    }

    // ---- for ------------------------------------------------------------------------------------------------

    private void forStatement() throws JsSyntaxException {
        next();
        expect(Token.LEFT_PARENTHESIS);
        boolean iterates = false;
        boolean over = false;
        if (token != Token.SEMICOLON) {
            boolean allowIn = scope.allowIn;
            scope.allowIn = false;
            boolean declares = token == Token.VAR || token == Token.CONST || token == Token.LET && letDeclaresInFor();
            List<Declaration> declarations = null;
            Node target = null;
            if (declares) {
                next();
                declarations = declarations();
            } else {
                target = expression();
            }
            if (!declares || declarations.size() == 1) {
                over = token == Token.IDENTIFIER && literalIs("of");
                iterates = over || token == Token.IN;
            }
            if (iterates) {
                next();
                if (declares) {
                    refuseInitializer(declarations.getFirst());
                } else if (!checkLoopTarget(target)) {
                    return;
                }
            } else if (declares) {
                requireInitializers(declarations);
            }
            scope.allowIn = allowIn;
        }
        if (iterates) {
            if (over) {
                assignment();
            } else {
                expression();
            }
        } else {
            forConditions();
        }
        expect(Token.RIGHT_PARENTHESIS);
        loopBody();
    }

    private boolean letDeclaresInFor() throws JsSyntaxException {
        return switch (peek()) {
            case IDENTIFIER, LEFT_BRACKET, LEFT_BRACE -> true;
            default -> false;
        };
    }

    private void refuseInitializer(Declaration declaration) throws JsSyntaxException {
        if (declaration.initialized) {
            error("for-in loop variable declaration may not have an initializer");
        }
    }

    /** @return false when goja gives up on the statement */
    private boolean checkLoopTarget(Node target) throws JsSyntaxException {
        switch (target.kind()) {
            case IDENTIFIER, MEMBER -> { }
            case OBJECT -> objectPattern(target, false);
            case ARRAY -> arrayPattern(target, false);
            default -> {
                error("Invalid left-hand side in for-in or for-of");
                skipToStatement();
                return false;
            }
        }
        return true;
    }

    private void forConditions() throws JsSyntaxException {
        expect(Token.SEMICOLON);
        if (token != Token.SEMICOLON) {
            expression();
        }
        expect(Token.SEMICOLON);
        if (token != Token.RIGHT_PARENTHESIS) {
            expression();
        }
    }

    // ---- declarations ---------------------------------------------------------------------------------------

    private record Declaration(boolean pattern, boolean initialized) {}

    private Declaration declaration() throws JsSyntaxException {
        Node target = bindingTarget();
        boolean initialized = token == Token.ASSIGN;
        if (initialized) {
            next();
            assignment();
        }
        return new Declaration(target.isPattern(), initialized);
    }

    private List<Declaration> declarations() throws JsSyntaxException {
        List<Declaration> list = new ArrayList<>(1);
        list.add(declaration());
        while (token == Token.COMMA) {
            next();
            list.add(declaration());
        }
        return list;
    }

    private void requireInitializers(List<Declaration> declarations) throws JsSyntaxException {
        for (Declaration declaration : declarations) {
            if (declaration.pattern && !declaration.initialized) {
                error("Missing initializer in destructuring declaration");
                return;
            }
        }
    }

    private void lexicalDeclaration() throws JsSyntaxException {
        next();
        if (!scope.allowLet) {
            error("Lexical declaration cannot appear in a single-statement context");
        }
        requireInitializers(declarations());
        semicolon();
    }

    // ---- functions and classes ------------------------------------------------------------------------------

    @Override
    Parameters parameters() throws JsSyntaxException {
        Scope current = scope;
        expect(Token.LEFT_PARENTHESIS);
        boolean inParameters = current.inParameters;
        current.inParameters = true;
        int count = 0;
        boolean hasRest = false;
        while (token != Token.RIGHT_PARENTHESIS && token != Token.EOF) {
            if (token == Token.ELLIPSIS) {
                next();
                toBindingTarget(assignment());
                hasRest = true;
                break;
            }
            declaration();
            count++;
            if (token != Token.RIGHT_PARENTHESIS) {
                expect(Token.COMMA);
            }
        }
        expect(Token.RIGHT_PARENTHESIS);
        current.inParameters = inParameters;
        return new Parameters(count, hasRest);
    }

    @Override
    int functionBody(boolean async, boolean allowAwait, boolean allowYield) throws JsSyntaxException {
        scope = new Scope(scope);
        scope.inFunction = true;
        scope.inAsync = async;
        scope.allowAwait = allowAwait;
        scope.allowYield = allowYield;
        int end = block();
        scope = scope.outer;
        return end;
    }

    @Override
    Node function(boolean declaration, boolean async, int start) throws JsSyntaxException {
        expect(Token.FUNCTION);
        boolean generator = token == Token.MULTIPLY;
        if (generator) {
            next();
        }
        // The name of a declaration belongs to the surrounding code, the name of an expression to the function itself.
        int declaredName = declaration ? functionName(true, start) : -1;
        int end = withYieldAndAwait(generator, async, () -> {
            int name = declaration ? declaredName : functionName(false, start);
            parameters();
            int bodyEnd = functionBody(async, async, generator);
            ranges.add(start, bodyEnd, name);
            return bodyEnd;
        });
        return Node.of(Kind.OTHER, end);
    }

    /** @return where the name is, or {@code start} for a function or class without one */
    private int functionName(boolean required, int start) throws JsSyntaxException {
        bindingNameToIdentifier();
        if (token != Token.IDENTIFIER) {
            if (required) {
                expect(Token.IDENTIFIER);
            }
            return start;
        }
        int at = idx;
        next();
        return at;
    }

    @Override
    Node classLiteral(boolean declaration) throws JsSyntaxException {
        if (declaration && !scope.allowLet) {
            unexpected();
        }
        int start = expect(Token.CLASS);
        int name = functionName(declaration, start);
        if (token != Token.LEFT_BRACE) {
            expect(Token.EXTENDS);
            leftHandSideAllowingCall();
        }
        expect(Token.LEFT_BRACE);
        while (token != Token.RIGHT_BRACE && token != Token.EOF) {
            if (token == Token.SEMICOLON) {
                next();
            } else if (!classElement()) {
                break;
            }
        }
        int end = expect(Token.RIGHT_BRACE) + 1;
        ranges.add(start, end, name);
        return Node.of(Kind.OTHER, end);
    }

    /** @return false when goja stops reading the class */
    private boolean classElement() throws JsSyntaxException {
        boolean isStatic = token == Token.STATIC && switch (peek()) {
            case ASSIGN, SEMICOLON, RIGHT_BRACE, LEFT_PARENTHESIS -> false;
            default -> true;
        };
        if (isStatic) {
            next();
            if (token == Token.LEFT_BRACE) {
                functionBody(false, true, false);
                return true;
            }
        }
        int start = idx;
        MethodKind kind = null;
        boolean async = false;
        if (literalIs("get") || literalIs("set")) {
            if (isModifier()) {
                kind = literalIs("get") ? MethodKind.GETTER : MethodKind.SETTER;
                next();
            }
        } else if (token == Token.ASYNC && isModifier()) {
            async = true;
            kind = MethodKind.METHOD;
            next();
        }
        boolean generator = token == Token.MULTIPLY && (kind == null || kind == MethodKind.METHOD);
        if (generator) {
            kind = MethodKind.METHOD;
            next();
        }
        Key key = propertyKey();
        if (key == null) {
            return true;
        }
        if (isStatic && !key.isPrivate() && key.text().equals("prototype")) {
            error("Classes may not have a static property named 'prototype'");
        }
        if (kind == null && token == Token.LEFT_PARENTHESIS) {
            kind = MethodKind.METHOD;
        }
        boolean isConstructor = !key.computed() && key.text().equals("constructor");
        if (kind == null) {
            return field(isConstructor);
        }
        boolean plainMethod = kind == MethodKind.METHOD && !async && !generator;
        if (isConstructor && (isStatic ? key.isPrivate() : !plainMethod)) {
            error("Class constructor may not be an accessor, an async method, a generator or a private method");
        }
        method(start, kind, generator, async);
        return true;
    }

    private boolean isModifier() throws JsSyntaxException {
        Token following = peek();
        return following != Token.SEMICOLON && following != Token.LEFT_PARENTHESIS;
    }

    private boolean field(boolean isConstructor) throws JsSyntaxException {
        if (isConstructor) {
            error("Classes may not have a field named 'constructor'");
        }
        if (token == Token.ASSIGN) {
            next();
            expression();
        }
        if (!implicitSemicolon && token != Token.SEMICOLON && token != Token.RIGHT_BRACE) {
            unexpected();
            return false;
        }
        return true;
    }
}
