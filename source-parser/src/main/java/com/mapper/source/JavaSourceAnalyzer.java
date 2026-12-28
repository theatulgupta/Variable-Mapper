package com.mapper.source;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Modifier;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.mapper.core.model.AnalysisRequest;
import com.mapper.core.model.DiagnosticError;
import com.mapper.core.model.MethodKey;
import com.mapper.core.model.SourceMethod;
import com.mapper.core.model.SourceIndex;
import com.mapper.core.spi.SourceAnalyzer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

// orchestrates a two-pass JavaParser scan: index project types first, then extract method evidence
public class JavaSourceAnalyzer implements SourceAnalyzer {

    private final JavaParser parser;

    public JavaSourceAnalyzer() {
        ParserConfiguration config = new ParserConfiguration();
        config.setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_25);
        this.parser = new JavaParser(config);
    }

    @Override
    public SourceIndex analyze(AnalysisRequest request) {
        Map<MethodKey, SourceMethod> methods = new TreeMap<>();
        List<DiagnosticError> errors = new ArrayList<>();

        Path sourceRoot = request.sourceDir();
        if (sourceRoot == null || !Files.isDirectory(sourceRoot)) {
            errors.add(new DiagnosticError("source-parser", String.valueOf(sourceRoot), "source directory not found"));
            return new SourceIndex(methods, errors);
        }

        List<Path> javaFiles = collectAllSourceFiles(sourceRoot, errors);
        List<ParsedFile> parsedFiles = new ArrayList<>();
        Map<String, String> globalTypeIndex = new LinkedHashMap<>();

        // pass 1: parse every file and build a project-wide index of type names
        for (Path file : javaFiles) {
            parseAndIndex(file, sourceRoot, parsedFiles, globalTypeIndex, errors);
        }

        // build class-to-fields, superclass/interface links, and static final constant tables in one pass
        Map<String, Map<String, String>> ownFieldsByClass = new HashMap<>();
        Map<String, String> superByClass = new HashMap<>();
        Map<String, List<String>> parentsByClass = new HashMap<>();
        Map<String, Map<String, String>> ownConstantsByClass = new HashMap<>();
        for (ParsedFile pf : parsedFiles) {
            indexHierarchyAndFields(pf, globalTypeIndex, ownFieldsByClass, superByClass, parentsByClass, ownConstantsByClass);
        }
        Map<String, String> qualifiedConstants = buildQualifiedConstants(ownConstantsByClass);

        // pass 2: extract methods now that nested types, inherited fields, and project constants are known
        for (ParsedFile pf : parsedFiles) {
            extractFile(pf, globalTypeIndex, ownFieldsByClass, superByClass, parentsByClass, ownConstantsByClass, qualifiedConstants, methods);
        }

        return new SourceIndex(methods, errors);
    }

    // collects .java files from the primary source root and any sibling multi-release folders (java11, java17, ...)
    private List<Path> collectAllSourceFiles(Path sourceRoot, List<DiagnosticError> errors) {
        List<Path> files = new ArrayList<>(collectJavaFiles(sourceRoot, errors));
        Path parent = sourceRoot.getParent();
        if (parent == null || !Files.isDirectory(parent)) {
            return files;
        }
        try (Stream<Path> siblings = Files.list(parent)) {
            siblings.filter(Files::isDirectory)
                    .filter(p -> !p.equals(sourceRoot))
                    .filter(p -> p.getFileName().toString().matches("java\\d+"))
                    .sorted()
                    .forEach(mr -> files.addAll(collectJavaFiles(mr, errors)));
        } catch (IOException ex) {
            errors.add(new DiagnosticError("source-parser", parent.toString(), "failed to scan multi-release dirs: " + ex.getMessage()));
        }
        return files;
    }

    private List<Path> collectJavaFiles(Path root, List<DiagnosticError> errors) {
        try (Stream<Path> walk = Files.walk(root)) {
            return walk.filter(p -> Files.isRegularFile(p) && p.toString().endsWith(".java"))
                    .sorted()
                    .toList();
        } catch (IOException ex) {
            errors.add(new DiagnosticError("source-parser", root.toString(), "failed to walk source dir: " + ex.getMessage()));
            return List.of();
        }
    }

    private void parseAndIndex(
            Path file,
            Path sourceRoot,
            List<ParsedFile> parsedFiles,
            Map<String, String> globalTypeIndex,
            List<DiagnosticError> errors
    ) {
        try {
            ParseResult<CompilationUnit> result = parser.parse(file);
            if (!result.isSuccessful() || result.getResult().isEmpty()) {
                errors.add(new DiagnosticError("source-parser", file.toString(), "failed to parse Java file: " + result.getProblems()));
                return;
            }
            CompilationUnit cu = result.getResult().get();
            String pkg = cu.getPackageDeclaration().map(pd -> pd.getNameAsString()).orElse("");
            Map<String, String> imports = TypeResolver.collectImports(cu);
            Map<String, String> staticImports = TypeResolver.collectStaticImports(cu);
            Path normRoot = sourceRoot.toAbsolutePath().normalize();
            Path normFile = file.toAbsolutePath().normalize();
            String relPath = normFile.startsWith(normRoot)
                    ? normRoot.relativize(normFile).toString().replace('\\', '/')
                    : normFile.getFileName().toString();

            // register non-local types by dotted, simple, and package-relative names
            cu.findAll(TypeDeclaration.class).forEach(td -> {
                boolean isLocalType = td.getParentNode()
                        .map(p -> p.getClass().getSimpleName().startsWith("Local"))
                        .orElse(false);
                if (isLocalType) {
                    return;
                }
                String jvmName = TypeResolver.fullTypeName(pkg, td);
                String dottedName = TypeResolver.fullDottedTypeName(pkg, td);
                globalTypeIndex.putIfAbsent(dottedName, jvmName);
                globalTypeIndex.putIfAbsent(td.getNameAsString(), jvmName);
                if (!pkg.isBlank() && dottedName.startsWith(pkg + ".")) {
                    globalTypeIndex.putIfAbsent(dottedName.substring(pkg.length() + 1), jvmName);
                }
            });

            parsedFiles.add(new ParsedFile(cu, pkg, relPath, imports, staticImports));
        } catch (IOException ex) {
            errors.add(new DiagnosticError("source-parser", file.toString(), "IO error reading source file: " + ex.getMessage()));
        }
    }

    // overrides colliding global simple names with types declared in the current package (per JLS precedence)
    private Map<String, String> withPackageAndImports(
            Map<String, String> globalTypeIndex,
            String pkg,
            Map<String, String> fileImports
    ) {
        Map<String, String> effective = new LinkedHashMap<>(globalTypeIndex);
        if (pkg != null && !pkg.isBlank()) {
            String prefix = pkg + ".";
            for (Map.Entry<String, String> entry : globalTypeIndex.entrySet()) {
                String key = entry.getKey();
                if (key.startsWith(prefix) && key.indexOf('.', prefix.length()) < 0) {
                    effective.put(key.substring(prefix.length()), entry.getValue());
                }
            }
        }
        effective.putAll(fileImports);
        return effective;
    }

    // records each class's declared fields, static final constants, and resolved parent/interface names
    private void indexHierarchyAndFields(
            ParsedFile pf,
            Map<String, String> globalTypeIndex,
            Map<String, Map<String, String>> ownFieldsByClass,
            Map<String, String> superByClass,
            Map<String, List<String>> parentsByClass,
            Map<String, Map<String, String>> ownConstantsByClass
    ) {
        String pkg = pf.pkg();
        Map<String, String> baseImports = withPackageAndImports(globalTypeIndex, pkg, pf.imports());
        Map<String, String> localNestedTypes = TypeResolver.collectNestedTypes(pf.cu(), pkg);

        for (ClassOrInterfaceDeclaration typeDecl : pf.cu().findAll(ClassOrInterfaceDeclaration.class)) {
            String className = TypeResolver.fullTypeName(pkg, typeDecl);
            Map<String, String> effectiveImports = new LinkedHashMap<>(baseImports);
            effectiveImports.putAll(localNestedTypes);
            effectiveImports = TypeResolver.withTypeParams(effectiveImports, typeDecl);

            ownFieldsByClass.put(className, CallableEvidenceExtractor.collectFields(typeDecl.getFields(), pkg, effectiveImports));
            Map<String, String> declaredConsts = ConstantExprEvaluator.collectDeclaredConstants(typeDecl.getFields());
            if (!declaredConsts.isEmpty()) {
                ownConstantsByClass.put(className, declaredConsts);
            }
            List<String> parents = new ArrayList<>();
            if (!typeDecl.getExtendedTypes().isEmpty()) {
                String superName = TypeResolver.resolveType(typeDecl.getExtendedTypes().get(0), pkg, effectiveImports);
                superByClass.put(className, superName);
                for (var ext : typeDecl.getExtendedTypes()) {
                    parents.add(TypeResolver.resolveType(ext, pkg, effectiveImports));
                }
            }
            for (var impl : typeDecl.getImplementedTypes()) {
                parents.add(TypeResolver.resolveType(impl, pkg, effectiveImports));
            }
            if (!parents.isEmpty()) {
                parentsByClass.put(className, parents);
            }
        }
    }

    // collects a class's own fields plus any fields inherited from parent classes in the project
    private Map<String, String> resolveInheritedFields(
            String className,
            Map<String, Map<String, String>> ownFieldsByClass,
            Map<String, String> superByClass
    ) {
        Map<String, String> merged = new LinkedHashMap<>();
        Set<String> visited = new HashSet<>();
        String current = className;
        while (current != null && visited.add(current)) {
            Map<String, String> own = ownFieldsByClass.get(current);
            if (own != null) {
                own.forEach(merged::putIfAbsent);
            }
            current = superByClass.get(current);
        }
        return merged;
    }

    // collects compile-time constants from a class, its superclasses, and all implemented/extended interfaces
    private Map<String, String> resolveInheritedConstants(
            String className,
            Map<String, Map<String, String>> ownConstantsByClass,
            Map<String, List<String>> parentsByClass
    ) {
        Map<String, String> merged = new LinkedHashMap<>();
        Set<String> visited = new HashSet<>();
        ArrayDeque<String> queue = new ArrayDeque<>();
        queue.add(className);
        while (!queue.isEmpty()) {
            String current = queue.poll();
            if (current == null || !visited.add(current)) {
                continue;
            }
            Map<String, String> own = ownConstantsByClass.get(current);
            if (own != null) {
                own.forEach(merged::putIfAbsent);
            }
            List<String> parents = parentsByClass.get(current);
            if (parents != null) {
                queue.addAll(parents);
            }
        }
        return merged;
    }

    // builds unambiguous 'SimpleOwner.CONST -> literal' entries for cross-class static final references
    private Map<String, String> buildQualifiedConstants(Map<String, Map<String, String>> ownConstantsByClass) {
        Map<String, String> result = new HashMap<>();
        Set<String> collisions = new HashSet<>();
        for (Map.Entry<String, Map<String, String>> entry : ownConstantsByClass.entrySet()) {
            String fqn = entry.getKey();
            int dot = fqn.lastIndexOf('.');
            String simple = dot >= 0 ? fqn.substring(dot + 1) : fqn;
            int dollar = simple.lastIndexOf('$');
            if (dollar >= 0) {
                simple = simple.substring(dollar + 1);
            }
            for (Map.Entry<String, String> c : entry.getValue().entrySet()) {
                String qKey = simple + "." + c.getKey();
                if (collisions.contains(qKey)) {
                    continue;
                }
                String existing = result.putIfAbsent(qKey, c.getValue());
                if (existing != null && !existing.equals(c.getValue())) {
                    result.remove(qKey);
                    collisions.add(qKey);
                }
            }
        }
        return result;
    }

    // collects cross-class constants referenced in this compilation unit via static import or Owner.CONST
    private Map<String, String> collectFileReferencedConstants(
            CompilationUnit cu,
            Map<String, String> staticImports,
            Map<String, String> qualifiedConstants
    ) {
        if (qualifiedConstants.isEmpty()) {
            return Map.of();
        }
        Map<String, String> referenced = new LinkedHashMap<>();
        staticImports.forEach((member, owner) -> {
            String val = qualifiedConstants.get(owner + "." + member);
            if (val != null) {
                referenced.putIfAbsent(member, val);
            }
        });
        cu.findAll(FieldAccessExpr.class).forEach(fa -> {
            String scope = fa.getScope().toString().trim();
            int dot = scope.lastIndexOf('.');
            String owner = dot >= 0 ? scope.substring(dot + 1) : scope;
            String qKey = owner + "." + fa.getNameAsString();
            String val = qualifiedConstants.get(qKey);
            if (val != null) {
                referenced.putIfAbsent(qKey, val);
            }
        });
        return referenced;
    }

    // extracts classes, interfaces, records, enums, and anonymous bodies from one compilation unit
    private void extractFile(
            ParsedFile pf,
            Map<String, String> globalTypeIndex,
            Map<String, Map<String, String>> ownFieldsByClass,
            Map<String, String> superByClass,
            Map<String, List<String>> parentsByClass,
            Map<String, Map<String, String>> ownConstantsByClass,
            Map<String, String> qualifiedConstants,
            Map<MethodKey, SourceMethod> methods
    ) {
        CompilationUnit cu = pf.cu();
        String pkg = pf.pkg();
        Map<String, String> baseImports = withPackageAndImports(globalTypeIndex, pkg, pf.imports());
        Map<String, String> localNestedTypes = TypeResolver.collectNestedTypes(cu, pkg);
        Map<String, String> fileConstants = collectFileReferencedConstants(cu, pf.staticImports(), qualifiedConstants);

        for (ClassOrInterfaceDeclaration typeDecl : cu.findAll(ClassOrInterfaceDeclaration.class)) {
            String className = TypeResolver.fullTypeName(pkg, typeDecl);
            Map<String, String> effectiveImports = new LinkedHashMap<>(baseImports);
            effectiveImports.putAll(localNestedTypes);
            effectiveImports = TypeResolver.withTypeParams(effectiveImports, typeDecl);

            Map<String, String> fields = resolveInheritedFields(className, ownFieldsByClass, superByClass);
            Map<String, String> constants = resolveInheritedConstants(className, ownConstantsByClass, parentsByClass);
            fileConstants.forEach(constants::putIfAbsent);
            // walk every enclosing outer class so Outer$Middle$Inner inherits from both Middle and Outer
            String outerCursor = className;
            int outerSplit;
            while ((outerSplit = outerCursor.lastIndexOf('$')) > 0) {
                outerCursor = outerCursor.substring(0, outerSplit);
                Map<String, String> outerFields = resolveInheritedFields(outerCursor, ownFieldsByClass, superByClass);
                outerFields.forEach(fields::putIfAbsent);
                Map<String, String> outerConsts = resolveInheritedConstants(outerCursor, ownConstantsByClass, parentsByClass);
                outerConsts.forEach(constants::putIfAbsent);
            }

            for (MethodDeclaration method : typeDecl.getMethods()) {
                Map<String, String> methodImports = TypeResolver.withTypeParams(effectiveImports, method);
                MethodKey key = TypeResolver.buildMethodKey(className, method, pkg, methodImports);
                boolean isStatic = method.getModifiers().contains(Modifier.staticModifier());
                methods.put(key, CallableEvidenceExtractor.extract(key, method, fields, isStatic, 0, pkg, methodImports, constants, pf.staticImports(), pf.relativePath()));
            }
            int ctorParamOffset = TypeResolver.outerEnclosingType(typeDecl, pkg).isPresent() ? 1 : 0;
            for (ConstructorDeclaration ctor : typeDecl.getConstructors()) {
                Map<String, String> ctorImports = TypeResolver.withTypeParams(effectiveImports, ctor);
                MethodKey key = TypeResolver.buildConstructorKey(typeDecl, className, ctor, pkg, ctorImports);
                methods.put(key, CallableEvidenceExtractor.extract(key, ctor, fields, false, ctorParamOffset, pkg, ctorImports, constants, pf.staticImports(), pf.relativePath()));
            }

            MemberTypeRegistrar.registerDefaultConstructor(typeDecl, className, pkg, pf.relativePath(), methods);
            MemberTypeRegistrar.registerAnonymousClasses(typeDecl, className, pkg, effectiveImports, fields, constants, pf.staticImports(), pf.relativePath(), methods);
        }

        for (RecordDeclaration recDecl : cu.findAll(RecordDeclaration.class)) {
            MemberTypeRegistrar.registerRecord(pkg, recDecl, baseImports, pf.staticImports(), pf.relativePath(), methods);
        }

        for (EnumDeclaration enumDecl : cu.findAll(EnumDeclaration.class)) {
            MemberTypeRegistrar.registerEnum(pkg, enumDecl, baseImports, pf.staticImports(), pf.relativePath(), methods);
        }
    }

    private record ParsedFile(CompilationUnit cu, String pkg, String relativePath, Map<String, String> imports, Map<String, String> staticImports) {
    }
}
