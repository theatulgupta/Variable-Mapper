package com.mapper.core.model;

import java.util.Locale;

// execution mode for variable-mapper
public enum MappingMode {
    DETERMINISTIC("deterministic"),
    HYBRID("hybrid"),
    LLM("llm");

    private final String id;

    MappingMode(String id) {
        this.id = id;
    }

    public String id() {
        return id;
    }

    public static MappingMode fromString(String value) {
        if (value == null || value.isBlank()) {
            return DETERMINISTIC;
        }
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "deterministic", "det" -> DETERMINISTIC;
            case "hybrid", "hyb" -> HYBRID;
            case "llm", "full", "pure-llm" -> LLM;
            default -> throw new IllegalArgumentException(
                    "Unknown mode '" + value + "'. Valid modes: deterministic, hybrid, llm");
        };
    }
}
