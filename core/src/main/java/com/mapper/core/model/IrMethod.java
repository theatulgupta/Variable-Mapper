package com.mapper.core.model;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

// stores a method's IR details indexed by line and defining variable so lookups stay fast
public final class IrMethod {

    private final MethodKey methodKey;
    private final int callDepth;
    private final List<IrVariable> variables;
    private final List<IrStmt> statements;
    private final String rawIr;
    private final boolean syntheticMethod;

    private final TreeMap<Integer, List<IrStmt>> stmtsByLine;
    private final Map<String, List<IrStmt>> defsByVar;

    public IrMethod(
            MethodKey methodKey,
            int callDepth,
            List<IrVariable> variables,
            List<IrStmt> statements,
            String rawIr,
            boolean syntheticMethod
    ) {
        this.methodKey = methodKey;
        this.callDepth = callDepth;
        this.variables = List.copyOf(variables);
        this.statements = List.copyOf(statements);
        this.rawIr = rawIr;
        this.syntheticMethod = syntheticMethod;

        TreeMap<Integer, List<IrStmt>> sByLine = new TreeMap<>();
        Map<String, List<IrStmt>> dByVar = new HashMap<>();
        for (IrStmt st : this.statements) {
            sByLine.computeIfAbsent(st.line(), k -> new ArrayList<>()).add(st);
            if (st.targetVar() != null) {
                dByVar.computeIfAbsent(st.targetVar(), k -> new ArrayList<>()).add(st);
            }
        }
        this.stmtsByLine = sByLine;
        this.defsByVar = dByVar;
    }

    public IrMethod(
            MethodKey methodKey,
            int callDepth,
            List<IrVariable> variables,
            List<IrStmt> statements,
            String rawIr
    ) {
        this(methodKey, callDepth, variables, statements, rawIr, false);
    }

    public MethodKey methodKey() {
        return methodKey;
    }

    public int callDepth() {
        return callDepth;
    }

    public List<IrVariable> variables() {
        return variables;
    }

    public List<IrStmt> statements() {
        return statements;
    }

    public String rawIr() {
        return rawIr;
    }

    public boolean syntheticMethod() {
        return syntheticMethod;
    }

    // returns statements emitted at the given source line, or an empty list
    public List<IrStmt> statementsAt(int line) {
        List<IrStmt> exact = stmtsByLine.get(line);
        return exact == null ? List.of() : exact;
    }

    // returns statements defining the given IR variable name in O(1) time
    public List<IrStmt> defsOf(String targetVar) {
        return defsByVar.getOrDefault(targetVar, List.of());
    }

    // returns statements whose source line falls within [startLine, endLine] in O(log M + k)
    public List<IrStmt> statementsInRange(int startLine, int endLine) {
        if (endLine < startLine) {
            return List.of();
        }
        List<IrStmt> result = new ArrayList<>();
        for (List<IrStmt> bucket : stmtsByLine.subMap(startLine, true, endLine, true).values()) {
            result.addAll(bucket);
        }
        return result;
    }
}
