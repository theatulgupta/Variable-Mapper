package com.mapper.core.model;

// source statement span and target variable used for same-line order and multi-line matching
public record SourceStmt(LineSpan span, StatementKind kind, String targetVar) {

    public SourceStmt(int line, StatementKind kind, String targetVar) {
        this(new LineSpan(line, line), kind, targetVar);
    }

    public int startLine() {
        return span.start();
    }

    public int endLine() {
        return span.end();
    }

    public boolean coversLine(int line) {
        return span.contains(line);
    }
}
