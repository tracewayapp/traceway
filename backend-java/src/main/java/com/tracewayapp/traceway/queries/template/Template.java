package com.tracewayapp.traceway.queries.template;

import com.tracewayapp.traceway.queries.text.GoStrings;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * A parsed Go {@code text/template} without loops and template calls, which could run without end. Missing keys of the
 * data render as empty text.
 */
public final class Template {
    final String text;
    final Node.Block root;
    final Map<String, Function> functions;

    private Template(String text, Node.Block root, Map<String, Function> functions) {
        this.text = text;
        this.root = root;
        this.functions = functions;
    }

    /** Throws {@link TemplateException}. The functions are added to those of the language and replace their names. */
    public static Template parse(String text, Map<String, Function> functions) {
        Set<String> names = new HashSet<>(Builtins.ALL.keySet());
        names.addAll(functions.keySet());
        Node.Block root = TemplateParser.parse(text, names);
        if (!isBounded(root)) {
            throw new TemplateException("range and template calls are not supported");
        }
        return new Template(text, root, functions);
    }

    private static boolean isBounded(Node.Block block) {
        if (block == null) {
            return true;
        }
        for (Node node : block.nodes()) {
            switch (node) {
                case Node.TemplateCall _ -> {
                    return false;
                }
                case Node.Branch branch -> {
                    if (branch.keyword().equals("range") || !isBounded(branch.body()) || !isBounded(branch.otherwise())) {
                        return false;
                    }
                }
                default -> { }
            }
        }
        return true;
    }

    /**
     * Throws {@link TemplateException} when a function fails or the text grows past {@code maxBytes}, the latter with
     * {@code tooLong} as its message.
     */
    public String render(Map<String, String> data, int maxBytes, String tooLong) {
        return new Execution(this, data, maxBytes, tooLong).run();
    }

    /** {@code template: :line:column: executing "" at <source>: problem}. */
    TemplateException error(Node node, String problem) {
        int position = node.position();
        int newline = position == 0 ? -1 : text.lastIndexOf('\n', position - 1);
        int line = 1 + (int) text.substring(0, position).chars().filter(c -> c == '\n').count();
        int column = GoStrings.utf8Length(text.substring(newline + 1, position));
        return new TemplateException("template: :" + line + ":" + column + ": executing \"\" at <" + node + ">: " + problem);
    }
}
