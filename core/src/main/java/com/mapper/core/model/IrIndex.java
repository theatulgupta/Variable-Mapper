package com.mapper.core.model;

import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

// stores all reachable IR methods in stable call-depth order plus extraction errors
public record IrIndex(
        Map<MethodKey, IrMethod> reachableMethods,
        List<DiagnosticError> errors
) {
    public IrIndex {
        // preserve reachable order: lowest call depth first, then signature for determinism
        Map<MethodKey, IrMethod> ordered = new LinkedHashMap<>();
        reachableMethods.entrySet().stream()
                .sorted(Comparator.<Map.Entry<MethodKey, IrMethod>>comparingInt(e -> e.getValue().callDepth())
                        .thenComparing(Map.Entry::getKey))
                .forEach(e -> ordered.put(e.getKey(), e.getValue()));
        reachableMethods = Collections.unmodifiableMap(ordered);
        errors = List.copyOf(errors);
    }
}
