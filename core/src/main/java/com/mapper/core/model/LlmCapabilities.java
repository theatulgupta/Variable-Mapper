package com.mapper.core.model;

// declares model/provider capabilities so prompt runners adapt without vendor checks
public record LlmCapabilities(
        boolean supportsStrictJsonSchema,
        boolean supportsTemperature,
        boolean supportsReasoningEffort,
        int maxContextTokens
) {
}
