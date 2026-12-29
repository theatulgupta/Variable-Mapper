package com.mapper.taie;

import com.mapper.core.model.MethodKey;
import pascal.taie.ir.exp.InstanceFieldAccess;
import pascal.taie.ir.exp.StaticFieldAccess;
import pascal.taie.language.classes.JMethod;
import pascal.taie.language.classes.Modifier;
import pascal.taie.language.type.Type;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

// Tai-e-specific signature, field, and synthetic-variable helpers
final class TaieTypeUtils {

    private static final Pattern CONST_VAR_PATTERN = Pattern.compile("%c[a-z]?-?\\d+");

    private TaieTypeUtils() {
    }

    static MethodKey toMethodKey(JMethod method) {
        List<String> params = method.getParamTypes().stream()
                .map(Type::getName)
                .toList();
        return MethodKey.of(method.getDeclaringClass().getName(), method.getReturnType().getName(), method.getName(), params);
    }

    static boolean isSyntheticOrBridge(JMethod method) {
        Set<Modifier> mods = method.getModifiers();
        return Modifier.hasSynthetic(mods) || mods.contains(Modifier.BRIDGE);
    }

    static boolean isSyntheticConstant(String varName) {
        // Tai-e 0.5.4 uses $null, %c0, %ci0, %ci-1, %cl0, %cf0, %cd0, %cs0 (older versions used %intconst0, etc.)
        return "$null".equals(varName)
                || CONST_VAR_PATTERN.matcher(varName).matches()
                || varName.startsWith("%intconst")
                || varName.startsWith("%longconst")
                || varName.startsWith("%floatconst")
                || varName.startsWith("%doubleconst")
                || varName.startsWith("%stringconst")
                || varName.startsWith("%nullconst");
    }

    static String extractFieldName(Object access) {
        if (access instanceof InstanceFieldAccess ifa) {
            return ifa.getFieldRef().getName();
        }
        if (access instanceof StaticFieldAccess sfa) {
            return sfa.getFieldRef().getName();
        }
        return null;
    }
}
