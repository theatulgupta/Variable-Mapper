package com.mapper.core.model;

import java.util.List;

// records one variable that stayed unmapped, ambiguous, or synthetic along with the reason
public record UnresolvedEntry(
        String methodSignature,
        String irVariable,
        int line,
        String status,
        String reason,
        List<String> candidates,
        List<String> rulesTried
) {
    public UnresolvedEntry {
        candidates = List.copyOf(candidates);
        rulesTried = List.copyOf(rulesTried);
    }
}
