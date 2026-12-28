package com.mapper.core.model;

// provider-agnostic structured JSON completion response with token, prompt-cache, and latency telemetry
public record LlmResponse(
        String rawJson,
        int promptTokens,
        int cachedPromptTokens,
        int completionTokens,
        long latencyMillis,
        boolean fromCache,
        String modelId
) {
    public LlmResponse(
            String rawJson,
            int promptTokens,
            int completionTokens,
            long latencyMillis,
            boolean fromCache,
            String modelId
    ) {
        this(rawJson, promptTokens, 0, completionTokens, latencyMillis, fromCache, modelId);
    }
}
