package com.mapper.core.model;

import java.util.List;
import java.util.Map;

// aggregated LLM telemetry, prompt-cache usage, cost estimate, and per-variable provenance
public record LlmStats(
        String providerId,
        String modelId,
        int methodsQueried,
        int apiCalls,
        int cacheHits,
        int promptTokens,
        int cachedPromptTokens,
        int completionTokens,
        double estimatedCostUsd,
        long totalLatencyMillis,
        int suggestionsAccepted,
        int suggestionsRejected,
        int cascadeUnlockedByDet,
        List<RejectedSuggestion> rejectedSuggestions,
        Map<String, List<ProvenanceEntry>> provenanceByMethod,
        List<MethodCostEntry> methodCosts
) {
    public LlmStats {
        rejectedSuggestions = List.copyOf(rejectedSuggestions);
        provenanceByMethod = Map.copyOf(provenanceByMethod);
        methodCosts = methodCosts == null ? List.of() : List.copyOf(methodCosts);
    }

    public LlmStats(
            String providerId,
            String modelId,
            int methodsQueried,
            int apiCalls,
            int cacheHits,
            int promptTokens,
            int cachedPromptTokens,
            int completionTokens,
            double estimatedCostUsd,
            long totalLatencyMillis,
            int suggestionsAccepted,
            int suggestionsRejected,
            int cascadeUnlockedByDet,
            List<RejectedSuggestion> rejectedSuggestions,
            Map<String, List<ProvenanceEntry>> provenanceByMethod
    ) {
        this(
                providerId, modelId, methodsQueried, apiCalls, cacheHits,
                promptTokens, cachedPromptTokens, completionTokens, estimatedCostUsd, totalLatencyMillis,
                suggestionsAccepted, suggestionsRejected, cascadeUnlockedByDet,
                rejectedSuggestions, provenanceByMethod, List.of()
        );
    }

    public LlmStats(
            String providerId,
            String modelId,
            int methodsQueried,
            int apiCalls,
            int cacheHits,
            int promptTokens,
            int completionTokens,
            long totalLatencyMillis,
            int suggestionsAccepted,
            int suggestionsRejected,
            int cascadeUnlockedByDet,
            List<RejectedSuggestion> rejectedSuggestions,
            Map<String, List<ProvenanceEntry>> provenanceByMethod
    ) {
        this(
                providerId, modelId, methodsQueried, apiCalls, cacheHits,
                promptTokens, 0, completionTokens, 0.0, totalLatencyMillis,
                suggestionsAccepted, suggestionsRejected, cascadeUnlockedByDet,
                rejectedSuggestions, provenanceByMethod
        );
    }

    public static final LlmStats NONE = new LlmStats(
            "none", "none", 0, 0, 0, 0, 0, 0, 0.0, 0L, 0, 0, 0, List.of(), Map.of(), List.of()
    );

    public record MethodCostEntry(
            String methodSignature,
            int apiCalls,
            int cacheHits,
            int promptTokens,
            int cachedPromptTokens,
            int completionTokens,
            double estimatedCostUsd,
            long latencyMillis
    ) {
    }

    public record RejectedSuggestion(
            String methodSignature,
            String irVariable,
            String proposedSource,
            int line,
            String reason
    ) {
    }

    public record ProvenanceEntry(
            String irVariable,
            String srcVariable,
            int line,
            String origin,
            double confidence,
            String reason
    ) {
    }
}
