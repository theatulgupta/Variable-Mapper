package com.mapper.core.model;

import java.util.List;
import java.util.stream.Collectors;

// common method signature format shared by the source parser and all framework adapters
public record MethodKey(String className, String returnType, String methodName, List<String> paramTypes)
        implements Comparable<MethodKey> {

    public MethodKey {
        paramTypes = List.copyOf(paramTypes);
    }

    public String signature() {
        String params = paramTypes.stream().collect(Collectors.joining(","));
        return "<" + className + ": " + returnType + " " + methodName + "(" + params + ")>";
    }

    public static MethodKey of(String className, String returnType, String methodName, List<String> paramTypes) {
        return new MethodKey(
                normalizeType(className),
                normalizeType(returnType),
                methodName,
                paramTypes.stream().map(MethodKey::normalizeType).toList()
        );
    }

    // strips whitespace and converts JVM slashes to dots so keys align across tools
    public static String normalizeType(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.trim().replace('/', '.').replaceAll("\\s+", "");
    }

    @Override
    public int compareTo(MethodKey other) {
        return this.signature().compareTo(other.signature());
    }

    @Override
    public String toString() {
        return signature();
    }
}
