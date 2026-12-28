package com.mapper.soot;

import com.mapper.core.model.MethodKey;
import soot.Modifier;
import soot.SootMethod;

import java.util.List;

// Soot-specific conversion and package filtering helpers
final class SootTypeUtils {

    private SootTypeUtils() {
    }

    static MethodKey toMethodKey(SootMethod method) {
        List<String> params = method.getParameterTypes().stream()
                .map(t -> t == null ? "" : t.toString())
                .toList();
        return MethodKey.of(method.getDeclaringClass().getName(), method.getReturnType().toString(), method.getName(), params);
    }

    static boolean isJdkOrLibrary(String className) {
        return className.startsWith("java.")
                || className.startsWith("javax.")
                || className.startsWith("jdk.")
                || className.startsWith("sun.")
                || className.startsWith("com.sun.");
    }

    // Java reuses the volatile bit as the bridge flag on methods
    static boolean isSyntheticOrBridge(SootMethod method) {
        int mods = method.getModifiers();
        return Modifier.isSynthetic(mods) || Modifier.isVolatile(mods);
    }
}
