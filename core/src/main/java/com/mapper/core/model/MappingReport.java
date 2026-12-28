package com.mapper.core.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

// collects all final mappings, unresolved items, diagnostics, and stats for one run
public record MappingReport(
        Map<MethodKey, List<MappingEntry>> mappedByMethod,
        List<UnresolvedEntry> unmappedVariables,
        List<UnresolvedEntry> syntheticVariables,
        List<String> missingSourceMethods,
        List<String> syntheticMethods,
        List<DiagnosticError> errors,
        int reachableMethodCount,
        int mappedVariableCount,
        int unmappedVariableCount,
        int syntheticVariableCount,
        int ambiguousVariableCount,
        MappingMode mode,
        LlmStats llmStats,
        TimingStats timing
) {
    public MappingReport {
        // keep caller's reachability order while sorting entries inside each method
        Map<MethodKey, List<MappingEntry>> ordered = new LinkedHashMap<>();
        mappedByMethod.forEach((key, entries) -> ordered.put(key, entries.stream().sorted().toList()));
        mappedByMethod = Collections.unmodifiableMap(ordered);
        unmappedVariables = List.copyOf(unmappedVariables);
        syntheticVariables = List.copyOf(syntheticVariables);
        missingSourceMethods = List.copyOf(missingSourceMethods);
        syntheticMethods = List.copyOf(syntheticMethods);
        errors = List.copyOf(errors);
        mode = mode == null ? MappingMode.DETERMINISTIC : mode;
        llmStats = llmStats == null ? LlmStats.NONE : llmStats;
        timing = timing == null ? TimingStats.NONE : timing;
    }

    public MappingReport(
            Map<MethodKey, List<MappingEntry>> mappedByMethod,
            List<UnresolvedEntry> unmappedVariables,
            List<UnresolvedEntry> syntheticVariables,
            List<String> missingSourceMethods,
            List<String> syntheticMethods,
            List<DiagnosticError> errors,
            int reachableMethodCount,
            int mappedVariableCount,
            int unmappedVariableCount,
            int syntheticVariableCount,
            int ambiguousVariableCount,
            MappingMode mode,
            LlmStats llmStats
    ) {
        this(
                mappedByMethod, unmappedVariables, syntheticVariables,
                missingSourceMethods, syntheticMethods, errors,
                reachableMethodCount, mappedVariableCount, unmappedVariableCount,
                syntheticVariableCount, ambiguousVariableCount,
                mode, llmStats, TimingStats.NONE
        );
    }

    public MappingReport(
            Map<MethodKey, List<MappingEntry>> mappedByMethod,
            List<UnresolvedEntry> unmappedVariables,
            List<UnresolvedEntry> syntheticVariables,
            List<String> missingSourceMethods,
            List<String> syntheticMethods,
            List<DiagnosticError> errors,
            int reachableMethodCount,
            int mappedVariableCount,
            int unmappedVariableCount,
            int syntheticVariableCount,
            int ambiguousVariableCount
    ) {
        this(
                mappedByMethod, unmappedVariables, syntheticVariables,
                missingSourceMethods, syntheticMethods, errors,
                reachableMethodCount, mappedVariableCount, unmappedVariableCount,
                syntheticVariableCount, ambiguousVariableCount,
                MappingMode.DETERMINISTIC, LlmStats.NONE, TimingStats.NONE
        );
    }

    // creates a copy of this report with monotonic wall-clock stage timings attached
    public MappingReport withTiming(TimingStats newTiming) {
        return new MappingReport(
                mappedByMethod, unmappedVariables, syntheticVariables,
                missingSourceMethods, syntheticMethods, errors,
                reachableMethodCount, mappedVariableCount, unmappedVariableCount,
                syntheticVariableCount, ambiguousVariableCount,
                mode, llmStats, newTiming
        );
    }

    // stores monotonic wall-clock durations (ms) for reproducible research comparisons
    public record TimingStats(
            long sourceParseMillis,
            long irExtractMillis,
            long matchingMillis,
            long totalMillis
    ) {
        public static final TimingStats NONE = new TimingStats(0L, 0L, 0L, 0L);
    }
}
