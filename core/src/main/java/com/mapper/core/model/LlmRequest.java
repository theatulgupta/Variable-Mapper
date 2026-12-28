package com.mapper.core.model;

// provider-agnostic structured JSON completion request
public record LlmRequest(
        String systemPrompt,
        String userPrompt,
        String schemaName,
        String jsonSchema,
        double temperature,
        int maxCompletionTokens,
        String cacheNamespace
) {
}
