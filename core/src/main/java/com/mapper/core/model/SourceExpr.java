package com.mapper.core.model;

// source expression paired with a normalized matching key and readable Java text
public record SourceExpr(LineSpan span, String key, String text) {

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
