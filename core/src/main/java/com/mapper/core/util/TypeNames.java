package com.mapper.core.util;

// shared type-name normalization and comparison helpers used by matching rules
public final class TypeNames {

    private TypeNames() {
    }

    public static String simpleName(String type) {
        if (type == null) {
            return "";
        }
        int dot = type.lastIndexOf('.');
        return dot >= 0 ? type.substring(dot + 1) : type;
    }

    public static boolean sameSimpleType(String first, String second) {
        if (first == null || second == null || first.isBlank() || second.isBlank()) {
            return false;
        }
        return first.equals(second) || simpleName(first).equals(simpleName(second));
    }
}
