package com.mapper.taie;

import com.mapper.core.model.IrExpr;
import com.mapper.core.model.IrMethod;
import com.mapper.core.model.IrStmt;
import com.mapper.core.model.IrVariable;
import com.mapper.core.model.MethodKey;
import com.mapper.core.model.StatementKind;
import com.mapper.core.model.VariableKind;
import pascal.taie.ir.IR;
import pascal.taie.ir.exp.ArrayAccess;
import pascal.taie.ir.exp.ArrayLengthExp;
import pascal.taie.ir.exp.BinaryExp;
import pascal.taie.ir.exp.CastExp;
import pascal.taie.ir.exp.InstanceFieldAccess;
import pascal.taie.ir.exp.InstanceOfExp;
import pascal.taie.ir.exp.InvokeDynamic;
import pascal.taie.ir.exp.InvokeInstanceExp;
import pascal.taie.ir.exp.InvokeSpecial;
import pascal.taie.ir.exp.NegExp;
import pascal.taie.ir.exp.NewArray;
import pascal.taie.ir.exp.NewInstance;
import pascal.taie.ir.exp.NewMultiArray;
import pascal.taie.ir.exp.Var;
import pascal.taie.ir.stmt.AssignLiteral;
import pascal.taie.ir.stmt.AssignStmt;
import pascal.taie.ir.stmt.Cast;
import pascal.taie.ir.stmt.Copy;
import pascal.taie.ir.stmt.Invoke;
import pascal.taie.ir.stmt.LoadArray;
import pascal.taie.ir.stmt.LoadField;
import pascal.taie.ir.stmt.New;
import pascal.taie.ir.stmt.Return;
import pascal.taie.ir.stmt.Stmt;
import pascal.taie.ir.stmt.StoreArray;
import pascal.taie.ir.stmt.StoreField;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

// converts a Tai-e IR into framework-agnostic IrMethod
final class TaieIrExtractor {

    private static final Pattern SPLIT_SUFFIX_PATTERN = Pattern.compile("#\\d+(?:_\\d+)*$");

    private TaieIrExtractor() {
    }

    static IrMethod extract(MethodKey key, int depth, IR ir, boolean isSynthetic) {
        Map<String, MutableIrVar> vars = new LinkedHashMap<>();
        List<IrStmt> statements = new ArrayList<>();

        // register implicit 'this' variable when present
        Var thisVar = ir.getThis();
        if (thisVar != null) {
            String thisType = thisVar.getType() == null ? "" : thisVar.getType().getName();
            vars.put(thisVar.getName(), new MutableIrVar(thisVar.getName(), thisType, VariableKind.THIS, -1, null));
        }

        // register formal parameters with their logical 0-based index
        List<Var> params = ir.getParams();
        for (int i = 0; i < params.size(); i++) {
            Var p = params.get(i);
            String paramType = p.getType() == null ? "" : p.getType().getName();
            String debugName = p.getName().startsWith("%") || p.getName().startsWith("temp$")
                    ? null : SPLIT_SUFFIX_PATTERN.matcher(p.getName()).replaceFirst("");
            vars.put(p.getName(), new MutableIrVar(p.getName(), paramType, VariableKind.PARAM, i, debugName));
        }

        // register remaining locals and temps, skipping synthetic literal holders
        for (Var v : ir.getVars()) {
            String varName = v.getName();
            if (!vars.containsKey(varName) && !TaieTypeUtils.isSyntheticConstant(varName)) {
                boolean isTemp = varName.startsWith("$") || varName.startsWith("temp$") || varName.startsWith("%");
                VariableKind kind = isTemp ? VariableKind.TEMP : VariableKind.LOCAL;
                // Tai-e adds '#N' or '#N_M' when splitting one local variable into multiple SSA-like variables
                String debugName = isTemp ? null : SPLIT_SUFFIX_PATTERN.matcher(varName).replaceFirst("");
                String varType = v.getType() == null ? "" : v.getType().getName();
                vars.put(varName, new MutableIrVar(varName, varType, kind, -1, debugName));
            }
        }

        // map synthetic constant-holder temps (e.g. $null -> "null", %intconst1 -> "0") and single-def constant casts
        Map<String, String> constants = new LinkedHashMap<>();
        constants.put("$null", "null");
        Map<String, Integer> defCounts = new LinkedHashMap<>();
        for (Stmt stmt : ir.getStmts()) {
            stmt.getDef().filter(Var.class::isInstance).map(d -> ((Var) d).getName())
                    .ifPresent(n -> defCounts.merge(n, 1, (a, b) -> (a == null ? 0 : a) + (b == null ? 0 : b)));
            if (stmt instanceof AssignLiteral al && TaieTypeUtils.isSyntheticConstant(al.getLValue().getName())) {
                String raw = al.getRValue().toString().trim();
                if (raw.endsWith(".class") && !raw.startsWith("\"")) {
                    raw = simpleTypeName(raw.substring(0, raw.length() - 6)) + ".class";
                }
                constants.put(al.getLValue().getName(), raw);
            }
        }
        for (Stmt stmt : ir.getStmts()) {
            if (stmt instanceof Cast cast) {
                String lhs = cast.getLValue().getName();
                String rhs = cast.getRValue().getValue().getName();
                if ((lhs.startsWith("%") || lhs.startsWith("temp$"))
                        && defCounts.getOrDefault(lhs, 0) == 1
                        && constants.containsKey(rhs)) {
                    constants.put(lhs, constants.get(rhs));
                    vars.remove(lhs);
                }
            }
        }

        // pre-scan constructor calls so 'new Foo(...)' carries its arguments
        Map<String, List<String>> ctorArgsByVar = new LinkedHashMap<>();
        for (Stmt stmt : ir.getStmts()) {
            if (stmt instanceof Invoke inv && inv.getInvokeExp() instanceof InvokeSpecial spec
                    && "<init>".equals(inv.getMethodRef().getName())
                    && !spec.getArgs().isEmpty()) {
                List<String> args = new ArrayList<>(spec.getArgs().size());
                for (Var arg : spec.getArgs()) {
                    args.add(token(arg, constants));
                }
                ctorArgsByVar.putIfAbsent(spec.getBase().getName(), args);
            }
        }

        // walk every Tai-e statement to record def/use lines, statement kind, and raw IR text
        StringBuilder raw = new StringBuilder();
        for (Stmt stmt : ir.getStmts()) {
            raw.append(stmt).append(System.lineSeparator());
            int line = stmt.getLineNumber();
            String lhsName = stmt.getDef().filter(Var.class::isInstance).map(d -> ((Var) d).getName()).orElse(null);
            List<String> rhsNames = new ArrayList<>();
            StatementKind kind = StatementKind.ASSIGN;
            String fieldName = null;
            String ownerClass = null;
            IrExpr irExpr = extractExpr(stmt, constants, lhsName, ctorArgsByVar);

            if (lhsName != null && vars.containsKey(lhsName) && line > 0) {
                vars.get(lhsName).defLines.add(line);
            }

            if (stmt instanceof Copy copy) {
                kind = StatementKind.COPY;
                String copyRhs = copy.getRValue().getName();
                if (vars.containsKey(copyRhs)) {
                    rhsNames.add(copyRhs);
                }
            } else if (stmt instanceof Cast cast) {
                kind = StatementKind.CAST;
                CastExp ce = cast.getRValue();
                String castRhs = ce.getValue().getName();
                if (vars.containsKey(castRhs)) {
                    rhsNames.add(castRhs);
                }
            } else if (stmt instanceof LoadField load) {
                kind = StatementKind.FIELD_READ;
                fieldName = TaieTypeUtils.extractFieldName(load.getFieldAccess());
                ownerClass = load.getFieldRef().getDeclaringClass().getName();
            } else if (stmt instanceof StoreField store) {
                kind = StatementKind.FIELD_WRITE;
                fieldName = TaieTypeUtils.extractFieldName(store.getFieldAccess());
            } else if (stmt instanceof Invoke inv) {
                kind = StatementKind.CALL;
                if (!(inv.getInvokeExp() instanceof InvokeDynamic)) {
                    ownerClass = inv.getMethodRef().getDeclaringClass().getName();
                }
            } else if (stmt instanceof Return ret && ret.getValue() != null) {
                kind = StatementKind.RETURN;
                String retVal = ret.getValue().getName();
                if (vars.containsKey(retVal)) {
                    rhsNames.add(retVal);
                }
            }

            for (var use : stmt.getUses()) {
                if (use instanceof Var uv && vars.containsKey(uv.getName())) {
                    if (line > 0) {
                        vars.get(uv.getName()).useLines.add(line);
                    }
                    rhsNames.add(uv.getName());
                }
            }

            statements.add(new IrStmt(line, kind, lhsName, rhsNames.stream().distinct().toList(), fieldName, irExpr, ownerClass));
        }

        List<IrVariable> irVars = vars.values().stream()
                .map(mv -> new IrVariable(mv.name, mv.type, mv.kind, mv.paramIndex, mv.debugName, mv.firstLine()))
                .toList();

        return new IrMethod(key, depth, irVars, statements, raw.toString(), isSynthetic);
    }

    // builds a normalized IrExpr so ExpressionRule can match Tai-e ops against source AST expressions
    private static IrExpr extractExpr(
            Stmt stmt,
            Map<String, String> constants,
            String lhsName,
            Map<String, List<String>> ctorArgsByVar
    ) {
        if (stmt instanceof New nw) {
            if (nw.getRValue() instanceof NewArray na) {
                return new IrExpr("newarray", List.of("#" + simpleTypeName(na.getType().toString().replace("[]", ""))));
            }
            if (nw.getRValue() instanceof NewMultiArray nma) {
                return new IrExpr("newarray", List.of("#" + simpleTypeName(nma.getType().toString().replace("[]", ""))));
            }
            if (nw.getRValue() instanceof NewInstance ni) {
                String typeName = "#" + simpleTypeName(ni.getType().getName());
                List<String> ctorArgs = lhsName == null ? null : ctorArgsByVar.get(lhsName);
                if (ctorArgs != null && !ctorArgs.isEmpty()) {
                    List<String> operands = new ArrayList<>(1 + ctorArgs.size());
                    operands.add(typeName);
                    operands.addAll(ctorArgs);
                    return new IrExpr("new", operands);
                }
                return new IrExpr("new", List.of(typeName));
            }
        }
        if (stmt instanceof Cast cast) {
            CastExp ce = cast.getRValue();
            return new IrExpr("cast", List.of(token(ce.getValue(), constants), "#" + simpleTypeName(ce.getCastType().getName())));
        }
        if (stmt instanceof Invoke inv
                && !(inv.getInvokeExp() instanceof InvokeDynamic)
                && !"<init>".equals(inv.getMethodRef().getName())) {
            List<String> operands = new ArrayList<>();
            if (inv.getInvokeExp() instanceof InvokeInstanceExp iie) {
                operands.add(token(iie.getBase(), constants));
            } else {
                operands.add("#" + simpleTypeName(inv.getMethodRef().getDeclaringClass().getName()));
            }
            operands.add("#" + inv.getMethodRef().getName());
            for (Var arg : inv.getInvokeExp().getArgs()) {
                operands.add(token(arg, constants));
            }
            return new IrExpr("call", operands);
        }
        if (stmt instanceof LoadField lf) {
            String fieldName = lf.getFieldRef().getName();
            if (lf.getFieldAccess() instanceof InstanceFieldAccess ifa) {
                return new IrExpr("fget", List.of(token(ifa.getBase(), constants), "#" + fieldName));
            }
            String owner = simpleTypeName(lf.getFieldRef().getDeclaringClass().getName());
            return new IrExpr("fget", List.of("#" + owner, "#" + fieldName));
        }
        if (stmt instanceof LoadArray la) {
            ArrayAccess aa = la.getArrayAccess();
            return new IrExpr("aload", List.of(token(aa.getBase(), constants), token(aa.getIndex(), constants)));
        }
        if (stmt instanceof StoreArray sa) {
            ArrayAccess aa = sa.getArrayAccess();
            return new IrExpr("astore", List.of(token(aa.getBase(), constants), token(aa.getIndex(), constants), token(sa.getRValue(), constants)));
        }
        if (stmt instanceof AssignStmt<?, ?> assign) {
            if (assign.getRValue() instanceof BinaryExp bin) {
                return new IrExpr(bin.getOperator().toString(), List.of(token(bin.getOperand1(), constants), token(bin.getOperand2(), constants)));
            }
            if (assign.getRValue() instanceof ArrayLengthExp len) {
                return new IrExpr("len", List.of(token(len.getBase(), constants)));
            }
            if (assign.getRValue() instanceof NegExp neg) {
                return new IrExpr("neg", List.of(token(neg.getValue(), constants)));
            }
            if (assign.getRValue() instanceof InstanceOfExp ioe) {
                return new IrExpr("instanceof", List.of(token(ioe.getValue(), constants), "#" + simpleTypeName(ioe.getCheckedType().getName())));
            }
        }
        return null;
    }

    private static String simpleTypeName(String raw) {
        int dot = raw.lastIndexOf('.');
        String s = dot >= 0 ? raw.substring(dot + 1) : raw;
        int dollar = s.lastIndexOf('$');
        if (dollar >= 0) {
            String after = s.substring(dollar + 1);
            // keep Outer$1 style anonymous class names intact instead of returning just "1"
            if (!after.isEmpty() && !after.chars().allMatch(Character::isDigit)) {
                return after;
            }
        }
        return s;
    }

    private static String token(Var var, Map<String, String> constants) {
        String name = var.getName();
        String lit = constants.get(name);
        return lit != null ? "#" + lit : name;
    }

    private static final class MutableIrVar {
        final String name;
        final String type;
        final VariableKind kind;
        final int paramIndex;
        final String debugName;
        final Set<Integer> defLines = new TreeSet<>();
        final Set<Integer> useLines = new TreeSet<>();

        MutableIrVar(String name, String type, VariableKind kind, int paramIndex, String debugName) {
            this.name = name;
            this.type = type;
            this.kind = kind;
            this.paramIndex = paramIndex;
            this.debugName = debugName;
        }

        int firstLine() {
            if (!defLines.isEmpty()) {
                return defLines.iterator().next();
            }
            if (!useLines.isEmpty()) {
                return useLines.iterator().next();
            }
            return -1;
        }
    }
}
