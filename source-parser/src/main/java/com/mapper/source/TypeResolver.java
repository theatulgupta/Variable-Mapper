package com.mapper.source;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.type.Type;
import com.mapper.core.model.MethodKey;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

// converts JavaParser type nodes into JVM-style names (using '$' for nested types)
public final class TypeResolver {

    // common java.lang types imported implicitly by the Java language
    private static final Set<String> JAVA_LANG_TYPES = Set.of(
            "String", "Object", "Integer", "Long", "Double", "Float", "Boolean",
            "Byte", "Short", "Character", "Void", "Class", "Throwable", "Exception",
            "RuntimeException", "Error", "StringBuilder", "StringBuffer", "Math", "System",
            "CharSequence", "Appendable", "Comparable", "Iterable", "Number", "Thread",
            "ThreadLocal", "Enum", "AutoCloseable", "Cloneable", "Runnable", "Process",
            "Runtime", "Package", "Module", "Record", "StackTraceElement",
            "NullPointerException", "IllegalArgumentException", "IllegalStateException",
            "UnsupportedOperationException", "IndexOutOfBoundsException", "ArithmeticException",
            "ClassCastException", "SecurityException", "NumberFormatException",
            "AssertionError", "ReflectiveOperationException"
    );

    private static final Set<String> PRIMITIVES = Set.of(
            "void", "boolean", "byte", "short", "char", "int", "long", "float", "double"
    );

    private TypeResolver() {
    }

    // maps simple imported class names to their fully-qualified names
    public static Map<String, String> collectImports(CompilationUnit cu) {
        Map<String, String> imports = new LinkedHashMap<>();
        cu.getImports().forEach(imp -> {
            if (!imp.isAsterisk() && !imp.isStatic()) {
                String full = imp.getNameAsString();
                imports.put(full.substring(full.lastIndexOf('.') + 1), full);
            }
        });
        return imports;
    }

    // maps statically imported member names (e.g. DISTANCE) and wildcard-imported same-file enum constants to their owner name
    public static Map<String, String> collectStaticImports(CompilationUnit cu) {
        Map<String, String> staticImports = new LinkedHashMap<>();
        Set<String> wildcardOwners = new TreeSet<>();
        cu.getImports().forEach(imp -> {
            if (!imp.isStatic()) {
                return;
            }
            String full = imp.getNameAsString();
            int lastDot = full.lastIndexOf('.');
            if (imp.isAsterisk()) {
                wildcardOwners.add(lastDot >= 0 ? full.substring(lastDot + 1) : full);
            } else if (lastDot > 0) {
                String member = full.substring(lastDot + 1);
                String owner = full.substring(0, lastDot);
                int ownerDot = owner.lastIndexOf('.');
                staticImports.put(member, ownerDot >= 0 ? owner.substring(ownerDot + 1) : owner);
            }
        });
        if (!wildcardOwners.isEmpty()) {
            cu.findAll(EnumDeclaration.class).forEach(ed -> {
                String enumName = ed.getNameAsString();
                if (wildcardOwners.contains(enumName)) {
                    ed.getEntries().forEach(entry -> staticImports.putIfAbsent(entry.getNameAsString(), enumName));
                }
            });
        }
        return staticImports;
    }

    // indexes all types declared in one file by their simple name to JVM '$' name
    public static Map<String, String> collectNestedTypes(CompilationUnit cu, String pkg) {
        Map<String, String> nested = new LinkedHashMap<>();
        cu.findAll(TypeDeclaration.class).forEach(td ->
                nested.putIfAbsent(td.getNameAsString(), fullTypeName(pkg, td)));
        return nested;
    }

    // replaces class-level generic names (like T) with their base type (like Object)
    public static Map<String, String> withTypeParams(Map<String, String> base, ClassOrInterfaceDeclaration typeDecl) {
        Map<String, String> copy = new LinkedHashMap<>(base);
        boolean changed = false;
        Node current = typeDecl;
        // walks outer classes so inner classes pick up generic bounds from their enclosing class
        while (current instanceof ClassOrInterfaceDeclaration cls) {
            if (!cls.getTypeParameters().isEmpty()) {
                changed = true;
                cls.getTypeParameters().forEach(tp -> {
                    String bound = tp.getTypeBound().isEmpty()
                            ? "java.lang.Object"
                            : resolveType(tp.getTypeBound().get(0), "", base);
                    copy.put(tp.getNameAsString(), bound);
                });
            }
            if (cls.isStatic() || cls.isInterface()) {
                break;
            }
            Node parent = cls.getParentNode().orElse(null);
            current = parent instanceof ClassOrInterfaceDeclaration ? parent : null;
        }
        return changed ? copy : base;
    }

    // replaces method-level generic names (like T) with their base type (like Object)
    public static Map<String, String> withTypeParams(Map<String, String> base, CallableDeclaration<?> callable) {
        if (callable.getTypeParameters().isEmpty()) {
            return base;
        }
        Map<String, String> copy = new LinkedHashMap<>(base);
        callable.getTypeParameters().forEach(tp -> {
            String bound = tp.getTypeBound().isEmpty()
                    ? "java.lang.Object"
                    : resolveType(tp.getTypeBound().get(0), "", base);
            copy.put(tp.getNameAsString(), bound);
        });
        return copy;
    }

    // returns the enclosing outer class name for non-static inner classes (used for hidden this$0)
    public static Optional<String> outerEnclosingType(ClassOrInterfaceDeclaration typeDecl, String pkg) {
        if (typeDecl.isStatic() || typeDecl.isInterface()) {
            return Optional.empty();
        }
        Node parent = typeDecl.getParentNode().orElse(null);
        while (parent != null) {
            if (parent instanceof ClassOrInterfaceDeclaration enclosing) {
                // member classes inside an interface are implicitly static and have no this$0
                if (enclosing.isInterface()) {
                    return Optional.empty();
                }
                return Optional.of(fullTypeName(pkg, enclosing));
            }
            parent = parent.getParentNode().orElse(null);
        }
        return Optional.empty();
    }

    // builds a JVM-aligned MethodKey for a regular method declaration
    public static MethodKey buildMethodKey(String className, MethodDeclaration method, String pkg, Map<String, String> imports) {
        String returnType = resolveType(method.getType(), pkg, imports);
        List<String> params = method.getParameters().stream()
                .filter(p -> !isReceiverParam(p))
                .map(p -> resolveParamType(p, pkg, imports))
                .toList();
        return MethodKey.of(className, returnType, method.getNameAsString(), params);
    }

    // builds a JVM-aligned MethodKey for a constructor, prepending this$0 when required
    public static MethodKey buildConstructorKey(
            ClassOrInterfaceDeclaration owner,
            String className,
            ConstructorDeclaration ctor,
            String pkg,
            Map<String, String> imports
    ) {
        List<String> params = new ArrayList<>();
        outerEnclosingType(owner, pkg).ifPresent(params::add);
        ctor.getParameters().stream()
                .filter(p -> !isReceiverParam(p))
                .forEach(p -> params.add(resolveParamType(p, pkg, imports)));
        return MethodKey.of(className, "void", "<init>", params);
    }

    private static boolean isReceiverParam(Parameter p) {
        String name = p.getNameAsString();
        return "this".equals(name) || name.endsWith(".this");
    }

    // formats a type declaration using JVM '$' separators for nested types
    public static String fullTypeName(String pkg, TypeDeclaration<?> typeDecl) {
        return buildQualifiedName(pkg, typeDecl, "$");
    }

    // formats a type declaration using source '.' separators for dotted lookup keys
    public static String fullDottedTypeName(String pkg, TypeDeclaration<?> typeDecl) {
        return buildQualifiedName(pkg, typeDecl, ".");
    }

    // resolves a parameter type and turns varargs T... into array syntax T[]
    public static String resolveParamType(Parameter param, String pkg, Map<String, String> imports) {
        String type = resolveType(param.getType(), pkg, imports);
        return param.isVarArgs() ? type + "[]" : type;
    }

    // resolves a JavaParser Type node including multi-dimensional array suffixes (e.g. int[][])
    public static String resolveType(Type type, String pkg, Map<String, String> imports) {
        String raw = type.asString().replaceAll("\\s+", "");
        StringBuilder brackets = new StringBuilder();
        while (raw.endsWith("[]")) {
            brackets.append("[]");
            raw = raw.substring(0, raw.length() - 2);
        }
        return resolveBaseType(raw, pkg, imports) + brackets;
    }

    // resolves a non-array type name against primitives, java.lang, imports, and the current package
    public static String resolveBaseType(String raw, String pkg, Map<String, String> imports) {
        // strip generic arguments while keeping nested suffixes (e.g. FileStore<?>.PageSerializationManager)
        String base = stripGenerics(raw);
        if (PRIMITIVES.contains(base)) {
            return base;
        }
        if (JAVA_LANG_TYPES.contains(base)) {
            return "java.lang." + base;
        }
        if (imports.containsKey(base)) {
            return imports.get(base);
        }
        if (base.contains(".")) {
            int firstDot = base.indexOf('.');
            String head = base.substring(0, firstDot);
            String tail = base.substring(firstDot + 1).replace('.', '$');
            if (imports.containsKey(head)) {
                return imports.get(head) + "$" + tail;
            }
            return base;
        }
        return pkg.isBlank() ? base : pkg + "." + base;
    }

    private static String buildQualifiedName(String pkg, TypeDeclaration<?> typeDecl, String nestedSeparator) {
        String simple = typeDecl.getNameAsString();
        // javac prefixes local classes and local records declared inside methods with '$1'
        boolean isLocalType = typeDecl.getParentNode()
                .map(p -> p.getClass().getSimpleName().startsWith("Local"))
                .orElse(false);
        StringBuilder name = new StringBuilder(isLocalType && "$".equals(nestedSeparator) ? "1" + simple : simple);
        Node parent = typeDecl.getParentNode().orElse(null);
        while (parent != null) {
            if (parent instanceof TypeDeclaration<?> enclosing) {
                name.insert(0, enclosing.getNameAsString() + nestedSeparator);
            }
            parent = parent.getParentNode().orElse(null);
        }
        return pkg.isBlank() ? name.toString() : pkg + "." + name;
    }

    // removes generic <...> blocks safely so nested class names after them stay intact
    private static String stripGenerics(String raw) {
        StringBuilder out = new StringBuilder(raw.length());
        int depth = 0;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '<') {
                depth++;
            } else if (c == '>') {
                if (depth > 0) {
                    depth--;
                }
            } else if (depth == 0) {
                out.append(c);
            }
        }
        return out.toString();
    }
}
