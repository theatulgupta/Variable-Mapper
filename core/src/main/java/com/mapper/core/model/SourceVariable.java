package com.mapper.core.model;

// single declared variable, parameter, receiver, or field from Java source
public record SourceVariable(
        String name,
        String type,
        VariableKind kind,
        int paramIndex,
        LineSpan scope
) {
    public boolean inScopeAt(int line) {
        if (kind == VariableKind.THIS || kind == VariableKind.PARAM || kind == VariableKind.FIELD) {
            return true;
        }
        return scope.contains(line);
    }

    public int scopeLength() {
        return scope.length();
    }
}
