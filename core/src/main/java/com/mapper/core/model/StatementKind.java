package com.mapper.core.model;

// lists the simplified statement kinds shared between source AST and framework IR
public enum StatementKind {
    ASSIGN,
    CALL,
    RETURN,
    COPY,
    CAST,
    PHI,
    FIELD_READ,
    FIELD_WRITE
}
