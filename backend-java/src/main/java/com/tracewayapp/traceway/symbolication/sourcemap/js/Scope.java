package com.tracewayapp.traceway.symbolication.sourcemap.js;

import java.util.ArrayList;
import java.util.List;

/** What a function body, or the program, allows at the current position. */
final class Scope {
    final Scope outer;
    boolean allowIn = true;
    boolean allowLet;
    boolean inIteration;
    boolean inSwitch;
    boolean inParameters;
    boolean inFunction;
    boolean inAsync;
    boolean allowAwait;
    boolean allowYield;
    final List<String> labels = new ArrayList<>();

    Scope(Scope outer) {
        this.outer = outer;
    }

    /** Labels of enclosing functions cannot be reached. */
    boolean hasLabel(String name) {
        for (Scope scope = this; scope != null; scope = scope.inFunction ? null : scope.outer) {
            if (scope.labels.contains(name)) {
                return true;
            }
        }
        return false;
    }
}
