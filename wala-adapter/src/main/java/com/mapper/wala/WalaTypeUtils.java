package com.mapper.wala;

import com.ibm.wala.classLoader.IMethod;
import com.ibm.wala.types.TypeReference;
import com.mapper.core.model.MethodKey;

import java.util.ArrayList;
import java.util.List;

// WALA-specific type descriptor and method signature helpers
final class WalaTypeUtils {

    private WalaTypeUtils() {
    }

    static MethodKey toMethodKey(IMethod method) {
        String className = toJavaType(method.getDeclaringClass().getReference());
        String returnType = toJavaType(method.getReturnType());
        int start = method.isStatic() ? 0 : 1;
        List<String> params = new ArrayList<>();
        for (int i = start; i < method.getNumberOfParameters(); i++) {
            params.add(toJavaType(method.getParameterType(i)));
        }
        return MethodKey.of(className, returnType, method.getName().toString(), params);
    }

    static String toJavaType(TypeReference ref) {
        String name = ref.getName().toString();
        if (ref.isPrimitiveType()) {
            return switch (name) {
                case "V" -> "void";
                case "Z" -> "boolean";
                case "B" -> "byte";
                case "S" -> "short";
                case "C" -> "char";
                case "I" -> "int";
                case "J" -> "long";
                case "F" -> "float";
                case "D" -> "double";
                default -> name;
            };
        }
        if (ref.isArrayType()) {
            return toJavaType(ref.getArrayElementType()) + "[]";
        }
        String stripped = name.startsWith("L") ? name.substring(1) : name;
        return stripped.replace('/', '.');
    }
}
