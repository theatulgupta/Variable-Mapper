package com.mapper.core.model;

import java.util.List;

// normalized IR expression (op + operand IR vars or '#'-prefixed literal constants)
public record IrExpr(String op, List<String> operands) {

    public IrExpr {
        operands = List.copyOf(operands);
    }

    public static String canonicalKey(String op, List<String> resolvedOperands) {
        return op + ":" + String.join(",", resolvedOperands);
    }
}
