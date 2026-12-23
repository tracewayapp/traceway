package com.tracewayapp.traceway.mcp.text;

/**
 * Who a knowledge chunk is rendered for. The chunks are written once; lines holding only {@code <!-- cli -->},
 * {@code <!-- mcp -->} or {@code <!-- end -->} enclose text that only one flavor gets.
 */
public enum Flavor {
    /** What the published skills say, in CLI commands. */
    CLI,
    /** What the MCP servers serve, in tool calls. */
    MCP;

    static final String MARK_CLI = "<!-- cli -->";
    static final String MARK_MCP = "<!-- mcp -->";
    static final String MARK_END = "<!-- end -->";

    /** Keeps the shared text and this flavor's marked text. */
    String select(String text) {
        StringBuilder out = new StringBuilder(text.length());
        Flavor open = null;
        int number = 0;
        for (String line : Lines.splitAfter(text)) {
            number++;
            switch (Lines.chomp(line)) {
                case MARK_CLI -> {
                    if (open != null) {
                        throw malformed(number, MARK_CLI + " inside a " + open.label() + " block");
                    }
                    open = CLI;
                }
                case MARK_MCP -> {
                    if (open == MCP) {
                        throw malformed(number, MARK_MCP + " inside an mcp block");
                    }
                    open = MCP;
                }
                case MARK_END -> {
                    if (open == null) {
                        throw malformed(number, MARK_END + " without an open block");
                    }
                    open = null;
                }
                default -> {
                    if (open == null || open == this) {
                        out.append(line);
                    }
                }
            }
        }
        if (open != null) {
            throw new IllegalArgumentException("unclosed " + open.label() + " block");
        }
        return out.toString();
    }

    private String label() {
        return this == CLI ? "cli" : "mcp";
    }

    private static IllegalArgumentException malformed(int line, String what) {
        return new IllegalArgumentException("line " + line + ": " + what);
    }
}
