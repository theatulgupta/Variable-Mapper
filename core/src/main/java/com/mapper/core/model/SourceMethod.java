package com.mapper.core.model;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

// stores a method's source details indexed by line, name, and parameter position
public final class SourceMethod {

    private final MethodKey methodKey;
    private final int startLine;
    private final int endLine;
    private final String relativePath;
    private final List<SourceVariable> variables;
    private final List<SourceStmt> statements;
    private final List<SourceExpr> expressions;

    private final SourceVariable thisVar;
    private final Map<Integer, SourceVariable> paramsByIndex;
    private final Map<String, List<SourceVariable>> varsByName;
    private final Map<Integer, List<SourceStmt>> stmtsByLine;
    private final TreeMap<Integer, List<SourceExpr>> exprsByLine;
    private final List<SourceStmt> multiLineStatements;
    private final List<SourceExpr> multiLineExpressions;

    public SourceMethod(
            MethodKey methodKey,
            int startLine,
            int endLine,
            String relativePath,
            List<SourceVariable> variables,
            List<SourceStmt> statements,
            List<SourceExpr> expressions
    ) {
        this.methodKey = methodKey;
        this.startLine = startLine;
        this.endLine = Math.max(startLine, endLine);
        this.relativePath = relativePath == null ? "" : relativePath;
        this.variables = List.copyOf(variables);
        this.statements = List.copyOf(statements);
        this.expressions = List.copyOf(expressions);

        // group 'this', parameters, and variables by name for quick lookups
        SourceVariable foundThis = null;
        Map<Integer, SourceVariable> pIdx = new HashMap<>();
        Map<String, List<SourceVariable>> byName = new HashMap<>();
        for (SourceVariable v : this.variables) {
            if (v.kind() == VariableKind.THIS && foundThis == null) {
                foundThis = v;
            } else if (v.kind() == VariableKind.PARAM && v.paramIndex() >= 0) {
                pIdx.putIfAbsent(v.paramIndex(), v);
            }
            byName.computeIfAbsent(v.name(), k -> new ArrayList<>()).add(v);
        }
        this.thisVar = foundThis;
        this.paramsByIndex = pIdx;
        this.varsByName = byName;

        Map<Integer, List<SourceStmt>> sByLine = new HashMap<>();
        List<SourceStmt> multiStmts = new ArrayList<>();
        for (SourceStmt st : this.statements) {
            sByLine.computeIfAbsent(st.startLine(), k -> new ArrayList<>()).add(st);
            if (st.endLine() > st.startLine()) {
                multiStmts.add(st);
            }
        }
        this.stmtsByLine = sByLine;
        this.multiLineStatements = List.copyOf(multiStmts);

        TreeMap<Integer, List<SourceExpr>> eByLine = new TreeMap<>();
        List<SourceExpr> multiExprs = new ArrayList<>();
        for (SourceExpr expr : this.expressions) {
            eByLine.computeIfAbsent(expr.startLine(), k -> new ArrayList<>()).add(expr);
            if (expr.endLine() > expr.startLine()) {
                multiExprs.add(expr);
            }
        }
        this.exprsByLine = eByLine;
        this.multiLineExpressions = List.copyOf(multiExprs);
    }

    public SourceMethod(
            MethodKey methodKey,
            int startLine,
            List<SourceVariable> variables,
            List<SourceStmt> statements,
            List<SourceExpr> expressions
    ) {
        this(methodKey, startLine, startLine, "", variables, statements, expressions);
    }

    public SourceMethod(
            MethodKey methodKey,
            int startLine,
            List<SourceVariable> variables,
            List<SourceStmt> statements
    ) {
        this(methodKey, startLine, startLine, "", variables, statements, List.of());
    }

    public MethodKey methodKey() {
        return methodKey;
    }

    public int startLine() {
        return startLine;
    }

    public int endLine() {
        return endLine;
    }

    public String relativePath() {
        return relativePath;
    }

    public List<SourceVariable> variables() {
        return variables;
    }

    public List<SourceStmt> statements() {
        return statements;
    }

    public List<SourceExpr> expressions() {
        return expressions;
    }

    public List<SourceExpr> multiLineExpressions() {
        return multiLineExpressions;
    }

    public Optional<SourceVariable> findThis() {
        return Optional.ofNullable(thisVar);
    }

    public Optional<SourceVariable> findParam(int index) {
        return Optional.ofNullable(paramsByIndex.get(index));
    }

    // prefers the innermost enclosing scope when nested blocks shadow a variable name
    public List<SourceVariable> findByNameInScope(String name, int line) {
        List<SourceVariable> bucket = varsByName.get(name);
        if (bucket == null) {
            return List.of();
        }
        List<SourceVariable> scoped = bucket.stream()
                .filter(v -> v.inScopeAt(line))
                .sorted(Comparator.comparingInt(SourceVariable::scopeLength))
                .toList();
        if (scoped.size() <= 1) {
            return scoped;
        }
        int smallest = scoped.get(0).scopeLength();
        return scoped.stream().filter(v -> v.scopeLength() == smallest).toList();
    }

    // returns statements starting on line, falling back to multi-line spans
    public List<SourceStmt> statementsAt(int line) {
        List<SourceStmt> exact = stmtsByLine.get(line);
        if (exact != null && !exact.isEmpty()) {
            return exact;
        }
        // fall back to multi-line statement spans when bytecode points to a continuation line
        return multiLineStatements.stream()
                .filter(s -> s.coversLine(line))
                .toList();
    }

    // returns expressions starting on line, falling back to multi-line spans
    public List<SourceExpr> expressionsAt(int line) {
        List<SourceExpr> exact = exprsByLine.get(line);
        if (exact != null && !exact.isEmpty()) {
            return exact;
        }
        return multiLineExpressions.stream()
                .filter(e -> e.coversLine(line))
                .toList();
    }

    // returns expressions whose start line falls within [startLine, endLine] in O(log E + k)
    public List<SourceExpr> expressionsInRange(int startLine, int endLine) {
        if (endLine < startLine) {
            return List.of();
        }
        List<SourceExpr> result = new ArrayList<>();
        for (List<SourceExpr> bucket : exprsByLine.subMap(startLine, true, endLine, true).values()) {
            result.addAll(bucket);
        }
        return result;
    }
}
