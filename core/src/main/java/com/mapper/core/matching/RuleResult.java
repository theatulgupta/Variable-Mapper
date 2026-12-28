package com.mapper.core.matching;

import java.util.List;

// holds the outcome of running one rule: matched, no match, or ambiguous tie
public record RuleResult(Status status, String sourceVariable, String reason, List<String> candidates) {

    public enum Status {
        MATCHED,
        NO_MATCH,
        AMBIGUOUS
    }

    public RuleResult {
        candidates = List.copyOf(candidates);
    }

    public static RuleResult matched(String sourceVariable, String reason) {
        return new RuleResult(Status.MATCHED, sourceVariable, reason, List.of(sourceVariable));
    }

    public static RuleResult noMatch(String reason) {
        return new RuleResult(Status.NO_MATCH, null, reason, List.of());
    }

    public static RuleResult ambiguous(List<String> candidates, String reason) {
        return new RuleResult(Status.AMBIGUOUS, null, reason, candidates);
    }
}
