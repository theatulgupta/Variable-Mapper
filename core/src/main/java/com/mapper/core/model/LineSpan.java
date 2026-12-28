package com.mapper.core.model;

// inclusive source line range shared by scopes, statements, and expressions
public record LineSpan(int start, int end) {

    public boolean contains(int line) {
        return line > 0 && start > 0 && line >= start && line <= end;
    }

    public int length() {
        if (start <= 0 || end < start) {
            return Integer.MAX_VALUE;
        }
        return end - start;
    }
}
