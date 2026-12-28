package com.mapper.core.model;

// describes plugin metadata without leaking framework classes into core
public record FrameworkDescriptor(String id, String variableFieldName, String irFileExtension) {
}
