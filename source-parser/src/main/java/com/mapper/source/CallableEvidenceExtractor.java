package com.mapper.source;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.TypePatternExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.SwitchEntry;
import com.github.javaparser.ast.stmt.TryStmt;
import com.mapper.core.model.LineSpan;
import com.mapper.core.model.SourceStmt;
import com.mapper.core.model.MethodKey;
import com.mapper.core.model.SourceMethod;
import com.mapper.core.model.SourceVariable;
import com.mapper.core.model.StatementKind;
import com.mapper.core.model.VariableKind;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

// walks a single method or constructor body to collect variables, scopes, statements, and expressions
final class CallableEvidenceExtractor {

    private CallableEvidenceExtractor() {
    }

    // builds SourceMethod for one callable; paramOffset skips synthetic JVM params (this$0 = 1, enum = 2)
    static SourceMethod extract(
            MethodKey key,
            CallableDeclaration<?> callable,
            Map<String, String> fields,
            boolean isStatic,
            int paramOffset,
            String pkg,
            Map<String, String> imports
    ) {
        return extract(key, callable, fields, isStatic, paramOffset, pkg, imports, Map.of());
    }

    static SourceMethod extract(
            MethodKey key,
            CallableDeclaration<?> callable,
            Map<String, String> fields,
            boolean isStatic,
            int paramOffset,
            String pkg,
            Map<String, String> imports,
            Map<String, String> inheritedConstants
    ) {
        Map<String, String> staticImports = callable.findCompilationUnit()
                .map(TypeResolver::collectStaticImports)
                .orElseGet(Map::of);
        return extract(key, callable, fields, isStatic, paramOffset, pkg, imports, inheritedConstants, staticImports);
    }

    static SourceMethod extract(
            MethodKey key,
            CallableDeclaration<?> callable,
            Map<String, String> fields,
            boolean isStatic,
            int paramOffset,
            String pkg,
            Map<String, String> imports,
            Map<String, String> inheritedConstants,
            Map<String, String> staticImports
    ) {
        return extract(key, callable, fields, isStatic, paramOffset, pkg, imports, inheritedConstants, staticImports, "");
    }

    static SourceMethod extract(
            MethodKey key,
            CallableDeclaration<?> callable,
            Map<String, String> fields,
            boolean isStatic,
            int paramOffset,
            String pkg,
            Map<String, String> imports,
            Map<String, String> inheritedConstants,
            Map<String, String> staticImports,
            String relativePath
    ) {
        int startLine = beginLine(callable);
        int endLine = endLine(callable);
        LineSpan methodSpan = new LineSpan(startLine, endLine);

        List<SourceVariable> variables = new ArrayList<>();
        List<SourceStmt> statements = new ArrayList<>();
        Set<String> declaredNames = new HashSet<>();

        // record implicit 'this' receiver for instance methods and constructors
        if (!isStatic) {
            variables.add(new SourceVariable("this", key.className(), VariableKind.THIS, -1, methodSpan));
        }

        // register formal parameters with their shifted JVM index, skipping explicit 'this' receiver syntax
        List<Parameter> params = callable.getParameters();
        int logicalIdx = 0;
        for (Parameter param : params) {
            String paramName = param.getNameAsString();
            if ("this".equals(paramName) || paramName.endsWith(".this")) {
                continue;
            }
            String type = TypeResolver.resolveParamType(param, pkg, imports);
            variables.add(new SourceVariable(paramName, type, VariableKind.PARAM, paramOffset + logicalIdx, methodSpan));
            declaredNames.add(paramName);
            logicalIdx++;
        }

        // add all class fields; SourceMethod.findByNameInScope picks the narrower local when shadowed
        fields.forEach((name, type) -> {
            variables.add(new SourceVariable(name, type, VariableKind.FIELD, -1, methodSpan));
            declaredNames.add(name);
        });

        collectBodyEvidence(callable, endLine, pkg, imports, variables, declaredNames, statements);
        collectUnaryUpdates(callable, declaredNames, statements);

        String simpleOwner = key.className();
        int lastDot = simpleOwner.lastIndexOf('.');
        if (lastDot >= 0) {
            simpleOwner = simpleOwner.substring(lastDot + 1);
        }
        int lastDollar = simpleOwner.lastIndexOf('$');
        if (lastDollar >= 0 && !isStatic) {
            // for nested classes, keep the top-level outer name so bare static calls like readop_14(d) match
            simpleOwner = simpleOwner.substring(0, simpleOwner.indexOf('$'));
        } else if (lastDollar >= 0) {
            simpleOwner = simpleOwner.substring(lastDollar + 1);
        }
        return new SourceMethod(
                key,
                startLine,
                endLine,
                relativePath,
                variables,
                statements,
                SourceExprExtractor.extract(callable, fields.keySet(), isStatic, simpleOwner, staticImports, inheritedConstants)
        );
    }

    // collects catch params, pattern bindings, locals, assignments, and returns from any body node
    static void collectBodyEvidence(
            Node root,
            int methodEnd,
            String pkg,
            Map<String, String> imports,
            List<SourceVariable> variables,
            Set<String> declaredNames,
            List<SourceStmt> statements
    ) {
        collectCatchParams(root, methodEnd, pkg, imports, variables, declaredNames);
        collectPatternBindings(root, methodEnd, pkg, imports, variables, declaredNames, statements);
        collectLocalDeclarations(root, methodEnd, pkg, imports, variables, declaredNames, statements);
        collectAssignments(root, statements);
        collectReturns(root, statements);
    }

    // collects field names and resolved types declared directly on a type
    static Map<String, String> collectFields(List<FieldDeclaration> fieldDecls, String pkg, Map<String, String> imports) {
        Map<String, String> fields = new LinkedHashMap<>();
        for (FieldDeclaration field : fieldDecls) {
            for (VariableDeclarator vd : field.getVariables()) {
                fields.put(vd.getNameAsString(), TypeResolver.resolveType(vd.getType(), pkg, imports));
            }
        }
        return fields;
    }

    // registers exception parameters scoped to their catch block body (keeps sibling catch blocks)
    private static void collectCatchParams(
            Node root,
            int methodEnd,
            String pkg,
            Map<String, String> imports,
            List<SourceVariable> variables,
            Set<String> declaredNames
    ) {
        root.findAll(CatchClause.class).forEach(cc -> {
            Parameter exParam = cc.getParameter();
            int declLine = beginLine(exParam, beginLine(cc));
            int scopeEnd = endLine(cc.getBody(), methodEnd);
            String type = TypeResolver.resolveType(exParam.getType(), pkg, imports);
            String name = exParam.getNameAsString();
            variables.add(new SourceVariable(name, type, VariableKind.LOCAL, -1, new LineSpan(declLine, scopeEnd)));
            declaredNames.add(name);
        });
    }

    // registers Java 16+ instanceof pattern binding variables as local cast defs (keeps sibling patterns)
    private static void collectPatternBindings(
            Node root,
            int methodEnd,
            String pkg,
            Map<String, String> imports,
            List<SourceVariable> variables,
            Set<String> declaredNames,
            List<SourceStmt> statements
    ) {
        root.findAll(TypePatternExpr.class).forEach(pattern -> {
            int declLine = beginLine(pattern);
            int scopeEnd = enclosingScopeEnd(pattern, methodEnd);
            String name = pattern.getNameAsString();
            String type = TypeResolver.resolveType(pattern.getType(), pkg, imports);
            variables.add(new SourceVariable(name, type, VariableKind.LOCAL, -1, new LineSpan(declLine, scopeEnd)));
            declaredNames.add(name);
            addStatement(statements, declLine, endLine(pattern), StatementKind.CAST, name);
        });
    }

    // registers local variable declarations including for, for-each, switch, and try-with-resources headers
    private static void collectLocalDeclarations(
            Node root,
            int methodEnd,
            String pkg,
            Map<String, String> imports,
            List<SourceVariable> variables,
            Set<String> declaredNames,
            List<SourceStmt> statements
    ) {
        root.findAll(VariableDeclarationExpr.class).forEach(vde -> {
            int scopeEnd = resolveScopeEnd(vde, methodEnd);
            for (VariableDeclarator vd : vde.getVariables()) {
                int declLine = beginLine(vd, beginLine(vde));
                int declEnd = endLine(vd, declLine);
                String name = vd.getNameAsString();
                String type = TypeResolver.resolveType(vd.getType(), pkg, imports);
                variables.add(new SourceVariable(name, type, VariableKind.LOCAL, -1, new LineSpan(declLine, scopeEnd)));
                declaredNames.add(name);
                if (vd.getInitializer().isPresent()) {
                    addStatement(statements, declLine, declEnd, classifyExpr(vd.getInitializer().get()), name);
                }
            }
        });
    }

    // records explicit variable/field assignments; skips array-element stores (targetVar == null)
    private static void collectAssignments(Node root, List<SourceStmt> statements) {
        root.findAll(AssignExpr.class).forEach(assign -> {
            String lhsName = extractTargetName(assign.getTarget());
            if (lhsName == null) {
                return;
            }
            int line = beginLine(assign);
            int assignEnd = endLine(assign, line);
            StatementKind kind = assign.getTarget() instanceof FieldAccessExpr ? StatementKind.FIELD_WRITE : classifyExpr(assign.getValue());
            addStatement(statements, line, assignEnd, kind, lhsName);
        });
    }

    // records ++ and -- mutations so loop counters appear as assignment targets
    static void collectUnaryUpdates(
            Node root,
            Set<String> declaredNames,
            List<SourceStmt> statements
    ) {
        root.findAll(UnaryExpr.class).forEach(unary -> {
            UnaryExpr.Operator op = unary.getOperator();
            if (op == UnaryExpr.Operator.POSTFIX_INCREMENT
                    || op == UnaryExpr.Operator.POSTFIX_DECREMENT
                    || op == UnaryExpr.Operator.PREFIX_INCREMENT
                    || op == UnaryExpr.Operator.PREFIX_DECREMENT) {
                int line = beginLine(unary);
                String target = extractTargetName(unary.getExpression());
                if (target != null && declaredNames.contains(target)) {
                    addStatement(statements, line, endLine(unary, line), StatementKind.ASSIGN, target);
                }
            }
        });
    }

    // records return statements
    private static void collectReturns(Node root, List<SourceStmt> statements) {
        root.findAll(ReturnStmt.class).forEach(ret -> {
            int line = beginLine(ret);
            int retEnd = endLine(ret, line);
            ret.getExpression().ifPresent(expr -> addStatement(statements, line, retEnd, StatementKind.RETURN, null));
        });
    }

    private static int resolveScopeEnd(VariableDeclarationExpr vde, int fallback) {
        Node parent = vde.getParentNode().orElse(null);
        if (parent instanceof ForStmt fs) {
            return endLine(fs.getBody(), fallback);
        }
        if (parent instanceof ForEachStmt fe) {
            return endLine(fe.getBody(), fallback);
        }
        if (parent instanceof TryStmt ts) {
            return endLine(ts.getTryBlock(), fallback);
        }
        return enclosingScopeEnd(vde, fallback);
    }

    // finds closing line of the nearest enclosing block or switch case
    private static int enclosingScopeEnd(Node node, int fallback) {
        Node current = node.getParentNode().orElse(null);
        while (current != null) {
            if (current instanceof BlockStmt block) {
                return endLine(block, fallback);
            }
            if (current instanceof SwitchEntry se) {
                return endLine(se, fallback);
            }
            current = current.getParentNode().orElse(null);
        }
        return fallback;
    }

    private static void addStatement(
            List<SourceStmt> statements,
            int startLine,
            int endLine,
            StatementKind kind,
            String targetVar
    ) {
        statements.add(new SourceStmt(new LineSpan(startLine, Math.max(startLine, endLine)), kind, targetVar));
    }

    private static StatementKind classifyExpr(Expression expr) {
        if (expr instanceof MethodCallExpr) {
            return StatementKind.CALL;
        }
        if (expr instanceof CastExpr) {
            return StatementKind.CAST;
        }
        if (expr instanceof FieldAccessExpr) {
            return StatementKind.FIELD_READ;
        }
        if (expr instanceof NameExpr) {
            return StatementKind.COPY;
        }
        return StatementKind.ASSIGN;
    }

    private static String extractTargetName(Expression target) {
        if (target instanceof NameExpr ne) {
            return ne.getNameAsString();
        }
        if (target instanceof FieldAccessExpr fa) {
            return fa.getNameAsString();
        }
        return null;
    }

    static int beginLine(Node node) {
        return beginLine(node, -1);
    }

    static int beginLine(Node node, int fallback) {
        return node.getBegin().map(p -> p.line).orElse(fallback);
    }

    static int endLine(Node node) {
        return endLine(node, -1);
    }

    static int endLine(Node node, int fallback) {
        return node.getEnd().map(p -> p.line).orElse(fallback);
    }
}
