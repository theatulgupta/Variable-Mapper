package com.mapper.core.model;

import com.mapper.core.util.TypeNames;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.regex.Pattern;

// keeps parsed source methods indexed for fast exact and simple-type-name lookups
public final class SourceIndex {

    private static final Pattern MULTI_RELEASE_PREFIX = Pattern.compile("^META-INF\\.versions\\.\\d+\\.");

    private final Map<MethodKey, SourceMethod> methods;
    private final Map<String, List<Map.Entry<MethodKey, SourceMethod>>> byNameAndArity;
    private final List<DiagnosticError> errors;

    public SourceIndex(Map<MethodKey, SourceMethod> methods, List<DiagnosticError> errors) {
        this.methods = Collections.unmodifiableMap(new TreeMap<>(methods));
        this.errors = List.copyOf(errors);
        Map<String, List<Map.Entry<MethodKey, SourceMethod>>> index = new HashMap<>();
        for (Map.Entry<MethodKey, SourceMethod> entry : this.methods.entrySet()) {
            index.computeIfAbsent(bucketKey(entry.getKey()), k -> new ArrayList<>()).add(entry);
        }
        this.byNameAndArity = index;
    }

    public Map<MethodKey, SourceMethod> methods() {
        return methods;
    }

    public List<DiagnosticError> errors() {
        return errors;
    }

    public Optional<SourceMethod> find(MethodKey key) {
        SourceMethod exact = methods.get(key);
        if (exact != null) {
            return Optional.of(exact);
        }
        // strip multi-release JAR prefixes (e.g. META-INF.versions.11.pkg.Cls -> pkg.Cls)
        MethodKey normalized = stripMultiReleasePrefix(key);
        if (normalized != key) {
            SourceMethod mrExact = methods.get(normalized);
            if (mrExact != null) {
                return Optional.of(mrExact);
            }
            key = normalized;
        }
        // fall back to a unique same-class/name/arity match by simple leaf type (handles wildcard/inherited nested types)
        List<Map.Entry<MethodKey, SourceMethod>> bucket = byNameAndArity.get(bucketKey(key));
        if (bucket == null) {
            return Optional.empty();
        }
        MethodKey lookupKey = key;
        List<SourceMethod> matches = bucket.stream()
                .filter(e -> matchesBySimpleTypes(e.getKey(), lookupKey))
                .map(Map.Entry::getValue)
                .toList();
        return matches.size() == 1 ? Optional.of(matches.get(0)) : Optional.empty();
    }

    private static MethodKey stripMultiReleasePrefix(MethodKey key) {
        String cls = key.className();
        if (cls.startsWith("META-INF.versions.")) {
            String stripped = MULTI_RELEASE_PREFIX.matcher(cls).replaceFirst("");
            return new MethodKey(stripped, key.returnType(), key.methodName(), key.paramTypes());
        }
        return key;
    }

    private static String bucketKey(MethodKey key) {
        return key.className() + "#" + key.methodName() + "/" + key.paramTypes().size();
    }

    private static boolean matchesBySimpleTypes(MethodKey sourceKey, MethodKey irKey) {
        if (!simpleLeaf(sourceKey.returnType()).equals(simpleLeaf(irKey.returnType()))) {
            return false;
        }
        for (int i = 0; i < sourceKey.paramTypes().size(); i++) {
            if (!simpleLeaf(sourceKey.paramTypes().get(i)).equals(simpleLeaf(irKey.paramTypes().get(i)))) {
                return false;
            }
        }
        return true;
    }

    // strips both package prefixes and outer enclosing '$' prefixes so Outer$Inner and Inner compare equal
    private static String simpleLeaf(String type) {
        String simple = TypeNames.simpleName(type);
        int dollar = simple.lastIndexOf('$');
        return dollar >= 0 ? simple.substring(dollar + 1) : simple;
    }
}
