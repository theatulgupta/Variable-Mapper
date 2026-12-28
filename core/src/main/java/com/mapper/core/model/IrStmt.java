package com.mapper.core.model;

import java.util.List;

// single IR statement defining/using variables at a source line
public record IrStmt(
        int line,
        StatementKind kind,
        String targetVar,
        List<String> readVars,
        String fieldName,
        IrExpr expr
) {
    public IrStmt {
        readVars = List.copyOf(readVars);
    }

    public IrStmt(int line, StatementKind kind, String targetVar, List<String> readVars, String fieldName) {
        this(line, kind, targetVar, readVars, fieldName, null);
    }
}
