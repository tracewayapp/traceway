package com.tracewayapp.traceway.queries.promql.engine;

import com.tracewayapp.traceway.queries.promql.labels.Labels;
import com.tracewayapp.traceway.queries.promql.parser.Expr;
import java.util.ArrayList;
import java.util.List;

/** One evaluation time of an operation: its operands at that time and the samples it produces. */
final class Step {
    /** Computes the samples of a step from its operands. */
    @FunctionalInterface
    interface Operation {
        void apply(Step step);
    }

    final QueryContext query;
    /** Milliseconds. */
    long time;
    final List<List<Sample>> operands;
    /** The arguments the operands were evaluated from. */
    final List<Expr> arguments;
    final List<Sample> out = new ArrayList<>();
    Annotations annotations;

    Step(QueryContext query, List<Expr> arguments) {
        this.query = query;
        this.arguments = arguments;
        this.operands = new ArrayList<>(arguments.size());
    }

    List<Sample> vector(int operand) {
        return operands.get(operand);
    }

    double scalar(int operand) {
        return operands.get(operand).getFirst().value();
    }

    String string(int argument) {
        return ((Expr.StringLiteral) arguments.get(argument)).value;
    }

    /** Adds the result of a function for an input sample, whose metric name no longer applies. */
    void emitUnnamed(Labels metric, double value) {
        out.add(new Sample(query.unnamed(metric), time, value, null, true));
    }

    void emit(double value) {
        out.add(Sample.of(value));
    }
}
