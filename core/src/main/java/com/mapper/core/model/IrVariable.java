package com.mapper.core.model;

// single IR variable or temp inside a method
public record IrVariable(
        String name,
        String type,
        VariableKind kind,
        int paramIndex,
        String debugName,
        int firstLine
) {
}
