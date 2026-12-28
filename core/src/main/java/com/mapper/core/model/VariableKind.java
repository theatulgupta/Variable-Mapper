package com.mapper.core.model;

// tags what role a variable plays in a method: receiver, parameter, local, field, or temp
public enum VariableKind {
    THIS,
    PARAM,
    LOCAL,
    FIELD,
    TEMP
}
