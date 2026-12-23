package com.tracewayapp.traceway.queries.promql.parser;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * The LALR(1) automaton of the PromQL grammar and the loop that runs it. The tables are the ones Prometheus ships: how
 * the automaton recovers from an error decides which message an invalid query gets, so a parser written by hand would
 * accept the same queries but report other errors.
 */
final class Grammar {
    private static final int LAST = 1439;
    private static final int ERROR_TOKEN = 2;
    private static final int END_TOKEN = 1;
    private static final int SIMPLE_STATE = -1000;

    private static final Map<String, short[]> TABLES = load();
    private static final short[] EXCEPTIONS = TABLES.get("EXCA");
    private static final short[] ACTIONS = TABLES.get("ACT");
    private static final short[] STATE_ACTIONS = TABLES.get("PACT");
    private static final short[] GOTOS = TABLES.get("PGO");
    private static final short[] LEFT_SIDES = TABLES.get("R1");
    private static final short[] LENGTHS = TABLES.get("R2");
    private static final short[] CHECKS = TABLES.get("CHK");
    private static final short[] DEFAULTS = TABLES.get("DEF");
    private static final short[] TOKENS = TABLES.get("TOK2");

    private Grammar() {}

    /** What the automaton needs from the parser: the next token and the action of a production. */
    interface Actions {
        /** The next token, null at the end of the input or after an error token. */
        TokenType read(Symbol symbol);

        /** Runs a production; {@code result} starts as a copy of the first symbol of its right side. */
        void reduce(int production, Symbol result, Operands operands);
    }

    /** The symbols of the right side of a production, counted from one. */
    record Operands(Symbol[] stack, int base) {
        Symbol get(int position) {
            return stack[base + position];
        }
    }

    /** A grammar symbol on the stack. Which of the values is set depends on the production that made it. */
    static final class Symbol {
        int state;
        Item item = Item.NONE;
        /** An {@link Expr}, or the list of arguments of a call. */
        Object node;
        /** Any other value. */
        Object value;

        Symbol copy() {
            Symbol copy = new Symbol();
            copy.item = item;
            copy.node = node;
            copy.value = value;
            return copy;
        }
    }

    private static Map<String, short[]> load() {
        Map<String, short[]> tables = new HashMap<>();
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
                Grammar.class.getResourceAsStream("grammar.txt"), StandardCharsets.US_ASCII))) {
            for (String line = in.readLine(); line != null; line = in.readLine()) {
                if (line.startsWith("#")) {
                    continue;
                }
                String[] parts = line.split(" ");
                short[] table = new short[parts.length - 1];
                for (int i = 0; i < table.length; i++) {
                    table[i] = Short.parseShort(parts[i + 1]);
                }
                tables.put(parts[0], table);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return tables;
    }

    static void run(Actions actions) {
        Symbol lookahead = new Symbol();
        Symbol[] stack = new Symbol[32];
        Symbol pushed = new Symbol();
        int top = -1;
        int state = 0;
        int token = -1;
        int recovering = 0;
        while (true) {
            if (pushed != null) {
                if (++top + 1 >= stack.length) {
                    stack = Arrays.copyOf(stack, stack.length * 2);
                }
                pushed.state = state;
                stack[top] = pushed;
                pushed = null;
            }
            int action = STATE_ACTIONS[state];
            if (action > SIMPLE_STATE) {
                if (token < 0) {
                    token = read(actions, lookahead);
                }
                action += token;
                if (action >= 0 && action < LAST && CHECKS[ACTIONS[action]] == token) {
                    state = ACTIONS[action];
                    pushed = lookahead.copy();
                    token = -1;
                    recovering = Math.max(0, recovering - 1);
                    continue;
                }
            }
            int production = DEFAULTS[state];
            if (production == -2) {
                if (token < 0) {
                    token = read(actions, lookahead);
                }
                production = exception(state, token);
                if (production < 0) {
                    return;
                }
            }
            if (production == 0) {
                if (recovering == 3) {
                    if (token == END_TOKEN) {
                        return;
                    }
                    token = -1;
                    continue;
                }
                recovering = 3;
                top = errorState(stack, top);
                if (top < 0) {
                    return;
                }
                state = ACTIONS[STATE_ACTIONS[stack[top].state] + ERROR_TOKEN];
                pushed = new Symbol();
                continue;
            }
            int base = top - LENGTHS[production];
            Symbol first = stack[base + 1];
            Symbol result = first == null ? new Symbol() : first.copy();
            state = after(production, stack[base].state);
            actions.reduce(production, result, new Operands(stack, base));
            top = base;
            pushed = result;
        }
    }

    private static int read(Actions actions, Symbol lookahead) {
        TokenType type = actions.read(lookahead);
        return type == null ? END_TOKEN : TOKENS[type.ordinal() + 2];
    }

    private static int exception(int state, int token) {
        int i = 0;
        while (EXCEPTIONS[i] != -1 || EXCEPTIONS[i + 1] != state) {
            i += 2;
        }
        i += 2;
        while (EXCEPTIONS[i] >= 0 && EXCEPTIONS[i] != token) {
            i += 2;
        }
        return EXCEPTIONS[i + 1];
    }

    /** The highest position on the stack whose state can shift the error token, -1 for none. */
    private static int errorState(Symbol[] stack, int top) {
        for (int i = top; i >= 0; i--) {
            int action = STATE_ACTIONS[stack[i].state] + ERROR_TOKEN;
            if (action >= 0 && action < LAST && CHECKS[ACTIONS[action]] == ERROR_TOKEN) {
                return i;
            }
        }
        return -1;
    }

    private static int after(int production, int state) {
        int left = LEFT_SIDES[production];
        int base = GOTOS[left];
        int index = base + state + 1;
        if (index < LAST && CHECKS[ACTIONS[index]] == -left) {
            return ACTIONS[index];
        }
        return ACTIONS[base];
    }
}
