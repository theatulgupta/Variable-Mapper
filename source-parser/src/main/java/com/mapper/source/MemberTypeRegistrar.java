package com.mapper.source;

import com.github.javaparser.ast.Modifier;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.mapper.core.model.LineSpan;
import com.mapper.core.model.MethodKey;
import com.mapper.core.model.SourceExpr;
import com.mapper.core.model.SourceMethod;
import com.mapper.core.model.SourceStmt;
import com.mapper.core.model.SourceVariable;
import com.mapper.core.model.VariableKind;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

// registers default constructors, records, enums, and anonymous inner classes using JVM '$' naming
final class MemberTypeRegistrar {

    private MemberTypeRegistrar() {
    }

    // creates the default no-arg constructor when a class does not write one explicitly
    static void registerDefaultConstructor(
            ClassOrInterfaceDeclaration typeDecl,
            String className,
            String pkg,
            String relativePath,
            Map<MethodKey, SourceMethod> methods
    ) {
        if (typeDecl.isInterface() || !typeDecl.getConstructors().isEmpty()) {
            return;
        }
        int start = CallableEvidenceExtractor.beginLine(typeDecl);
        int end = CallableEvidenceExtractor.endLine(typeDecl);
        var outer = TypeResolver.outerEnclosingType(typeDecl, pkg);
        List<String> ctorParams = outer.map(List::of).orElseGet(List::of);
        List<SourceVariable> vars = new ArrayList<>();
        LineSpan span = new LineSpan(start, end);
        vars.add(new SourceVariable("this", className, VariableKind.THIS, -1, span));
        outer.ifPresent(outerType -> vars.add(
                new SourceVariable("this$0", outerType, VariableKind.PARAM, 0, span)
        ));
        MethodKey defaultCtor = MethodKey.of(className, "void", "<init>", ctorParams);
        methods.putIfAbsent(defaultCtor, new SourceMethod(defaultCtor, start, end, relativePath, vars, List.of(), List.of()));
    }

    // assigns sequential $1, $2, ... names to direct anonymous classes inside a type body
    static void registerAnonymousClasses(
            Node container,
            String ownerName,
            String pkg,
            Map<String, String> imports,
            Map<String, String> outerFields,
            Map<String, String> outerConstants,
            Map<String, String> staticImports,
            String relativePath,
            Map<MethodKey, SourceMethod> methods
    ) {
        int[] counter = {0};
        visitForAnonymous(container, container, ownerName, counter, pkg, imports, outerFields, outerConstants, staticImports, relativePath, methods);
    }

    private static void visitForAnonymous(
            Node root,
            Node current,
            String ownerName,
            int[] counter,
            String pkg,
            Map<String, String> imports,
            Map<String, String> outerFields,
            Map<String, String> outerConstants,
            Map<String, String> staticImports,
            String relativePath,
            Map<MethodKey, SourceMethod> methods
    ) {
        for (Node child : current.getChildNodes()) {
            // stop at nested named types because they maintain their own anonymous class counter
            if (child != root && child instanceof TypeDeclaration<?>) {
                continue;
            }
            if (child instanceof ObjectCreationExpr oce && oce.getAnonymousClassBody().isPresent()) {
                counter[0]++;
                String anonName = ownerName + "$" + counter[0];
                int[] nestedCounter = {0};
                List<FieldDeclaration> anonFieldDecls = new ArrayList<>();
                for (var member : oce.getAnonymousClassBody().get()) {
                    if (member instanceof FieldDeclaration fd) {
                        anonFieldDecls.add(fd);
                    }
                }
                Map<String, String> mergedFields = new LinkedHashMap<>(
                        CallableEvidenceExtractor.collectFields(anonFieldDecls, pkg, imports)
                );
                outerFields.forEach(mergedFields::putIfAbsent);
                Map<String, String> mergedConsts = new LinkedHashMap<>(
                        ConstantExprEvaluator.collectDeclaredConstants(anonFieldDecls)
                );
                outerConstants.forEach(mergedConsts::putIfAbsent);
                for (var member : oce.getAnonymousClassBody().get()) {
                    if (member instanceof MethodDeclaration md) {
                        MethodKey key = TypeResolver.buildMethodKey(anonName, md, pkg, imports);
                        methods.put(key, CallableEvidenceExtractor.extract(
                                key, md, mergedFields, false, 0, pkg, imports, mergedConsts, staticImports, relativePath
                        ));
                        visitForAnonymous(md, md, anonName, nestedCounter, pkg, imports, mergedFields, mergedConsts, staticImports, relativePath, methods);
                    }
                }
                continue;
            }
            visitForAnonymous(root, child, ownerName, counter, pkg, imports, outerFields, outerConstants, staticImports, relativePath, methods);
        }
    }

    // registers enum methods, constructors (with hidden String/int params), and constant class bodies
    static void registerEnum(
            String pkg,
            EnumDeclaration enumDecl,
            Map<String, String> imports,
            Map<String, String> staticImports,
            String relativePath,
            Map<MethodKey, SourceMethod> methods
    ) {
        String enumName = TypeResolver.fullTypeName(pkg, enumDecl);
        Map<String, String> fields = CallableEvidenceExtractor.collectFields(enumDecl.getFields(), pkg, imports);
        Map<String, String> consts = ConstantExprEvaluator.collectDeclaredConstants(enumDecl.getFields());

        for (MethodDeclaration md : enumDecl.getMethods()) {
            MethodKey key = TypeResolver.buildMethodKey(enumName, md, pkg, imports);
            boolean isStatic = md.getModifiers().contains(Modifier.staticModifier());
            methods.put(key, CallableEvidenceExtractor.extract(key, md, fields, isStatic, 0, pkg, imports, consts, staticImports, relativePath));
        }

        // javac prepends synthetic (String name, int ordinal) parameters at indices 0 and 1 to every enum constructor
        for (ConstructorDeclaration ctor : enumDecl.getConstructors()) {
            List<String> params = new ArrayList<>();
            params.add("java.lang.String");
            params.add("int");
            ctor.getParameters().forEach(p -> params.add(TypeResolver.resolveParamType(p, pkg, imports)));
            MethodKey key = MethodKey.of(enumName, "void", "<init>", params);
            methods.put(key, CallableEvidenceExtractor.extract(key, ctor, fields, false, 2, pkg, imports, consts, staticImports, relativePath));
        }

        // enum constants with overriding bodies compile to Enum$1, Enum$2, ...
        int constIdx = 0;
        for (var entry : enumDecl.getEntries()) {
            if (entry.getClassBody().isEmpty()) {
                continue;
            }
            constIdx++;
            String constClass = enumName + "$" + constIdx;
            for (var member : entry.getClassBody()) {
                if (member instanceof MethodDeclaration md) {
                    MethodKey key = TypeResolver.buildMethodKey(constClass, md, pkg, imports);
                    methods.put(key, CallableEvidenceExtractor.extract(key, md, fields, false, 0, pkg, imports, consts, staticImports, relativePath));
                }
            }
        }

        MethodKey defaultEnumCtor = MethodKey.of(enumName, "void", "<init>", List.of("java.lang.String", "int"));
        int start = CallableEvidenceExtractor.beginLine(enumDecl);
        int end = CallableEvidenceExtractor.endLine(enumDecl);
        LineSpan enumSpan = new LineSpan(start, end);
        List<SourceVariable> defaultEnumVars = List.of(
                new SourceVariable("this", enumName, VariableKind.THIS, -1, enumSpan),
                new SourceVariable("name", "java.lang.String", VariableKind.PARAM, 0, enumSpan),
                new SourceVariable("ordinal", "int", VariableKind.PARAM, 1, enumSpan)
        );
        methods.putIfAbsent(defaultEnumCtor, new SourceMethod(defaultEnumCtor, start, end, relativePath, defaultEnumVars, List.of(), List.of()));
    }

    // registers the default constructor, getters, equals, hashCode, and toString for a record
    static void registerRecord(
            String pkg,
            RecordDeclaration recDecl,
            Map<String, String> imports,
            Map<String, String> staticImports,
            String relativePath,
            Map<MethodKey, SourceMethod> methods
    ) {
        String recName = TypeResolver.fullTypeName(pkg, recDecl);
        int start = CallableEvidenceExtractor.beginLine(recDecl);
        int end = CallableEvidenceExtractor.endLine(recDecl);
        List<Parameter> components = recDecl.getParameters();
        List<String> paramTypes = components.stream()
                .map(p -> TypeResolver.resolveType(p.getType(), pkg, imports))
                .toList();

        LineSpan recSpan = new LineSpan(start, end);
        List<SourceVariable> ctorVars = new ArrayList<>();
        ctorVars.add(new SourceVariable("this", recName, VariableKind.THIS, -1, recSpan));
        for (int i = 0; i < components.size(); i++) {
            Parameter c = components.get(i);
            String type = paramTypes.get(i);
            ctorVars.add(new SourceVariable(c.getNameAsString(), type, VariableKind.PARAM, i, recSpan));
            ctorVars.add(new SourceVariable(c.getNameAsString(), type, VariableKind.FIELD, -1, recSpan));

            MethodKey accessorKey = MethodKey.of(recName, type, c.getNameAsString(), List.of());
            methods.putIfAbsent(accessorKey, new SourceMethod(
                    accessorKey, start, end, relativePath,
                    List.of(new SourceVariable("this", recName, VariableKind.THIS, -1, recSpan)),
                    List.of(), List.of()
            ));
        }

        MethodKey ctorKey = MethodKey.of(recName, "void", "<init>", paramTypes);
        List<SourceStmt> ctorStmts = new ArrayList<>();
        List<SourceExpr> ctorExprs = new ArrayList<>();
        Set<String> compNames = new HashSet<>();
        components.forEach(c -> compNames.add(c.getNameAsString()));
        for (var compact : recDecl.getCompactConstructors()) {
            CallableEvidenceExtractor.collectBodyEvidence(compact.getBody(), end, pkg, imports, ctorVars, compNames, ctorStmts);
            CallableEvidenceExtractor.collectUnaryUpdates(compact.getBody(), compNames, ctorStmts);
            ctorExprs.addAll(SourceExprExtractor.extractFromNode(
                    compact.getBody(), compNames, compNames, false, recDecl.getNameAsString(), staticImports
            ));
        }
        methods.putIfAbsent(ctorKey, new SourceMethod(ctorKey, start, end, relativePath, ctorVars, ctorStmts, ctorExprs));
        SourceVariable recThis = new SourceVariable("this", recName, VariableKind.THIS, -1, recSpan);
        SourceVariable eqParam = new SourceVariable("o", "java.lang.Object", VariableKind.PARAM, 0, recSpan);
        methods.putIfAbsent(MethodKey.of(recName, "boolean", "equals", List.of("java.lang.Object")),
                new SourceMethod(MethodKey.of(recName, "boolean", "equals", List.of("java.lang.Object")), start, end, relativePath, List.of(recThis, eqParam), List.of(), List.of()));
        methods.putIfAbsent(MethodKey.of(recName, "int", "hashCode", List.of()),
                new SourceMethod(MethodKey.of(recName, "int", "hashCode", List.of()), start, end, relativePath, List.of(recThis), List.of(), List.of()));
        methods.putIfAbsent(MethodKey.of(recName, "java.lang.String", "toString", List.of()),
                new SourceMethod(MethodKey.of(recName, "java.lang.String", "toString", List.of()), start, end, relativePath, List.of(recThis), List.of(), List.of()));
    }
}
