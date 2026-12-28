package com.mapper.core.pipeline;

import com.mapper.core.model.MethodKey;

// optional callback for reporting pipeline stage, method, and variable progress without coupling core to any UI
public interface ProgressListener {

    ProgressListener NOOP = new ProgressListener() {
    };

    default void onStageStart(int stage, int totalStages, String label) {
    }

    default void onStageDone(int stage, int totalStages, String label, long elapsedMillis, String detail) {
    }

    default void onMatchingStart(int totalMethods) {
    }

    default void onMethodStart(int index, int totalMethods, MethodKey methodKey, int variableCount) {
    }

    default void onVariableResolved(MethodKey methodKey, String irVariable, String srcOrReason, int line, String status) {
    }

    default void onMethodDone(
            int index,
            int totalMethods,
            MethodKey methodKey,
            int published,
            int identity,
            int synthetic,
            int unmapped,
            int ambiguous
    ) {
    }

    default void onLlmAttempt(
            MethodKey methodKey,
            int attempt,
            int maxAttempts,
            int targetCount,
            boolean fromCache,
            long latencyMillis
    ) {
    }

    // reports live per-call and running USD cost right as each LLM call finishes
    default void onLlmAttempt(
            MethodKey methodKey,
            int attempt,
            int maxAttempts,
            int targetCount,
            boolean fromCache,
            long latencyMillis,
            double callCostUsd,
            double runningTotalCostUsd
    ) {
        onLlmAttempt(methodKey, attempt, maxAttempts, targetCount, fromCache, latencyMillis);
    }

    default void onLlmCheck(
            MethodKey methodKey,
            int attempt,
            String irVariable,
            String target,
            boolean passed,
            String detail
    ) {
    }

    default void onLlmRetry(MethodKey methodKey, int nextAttempt, int maxAttempts, int failedCount) {
    }
}
