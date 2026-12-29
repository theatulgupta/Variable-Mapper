package com.mapper.soot;

import com.mapper.core.model.IrExpr;
import com.mapper.core.model.IrMethod;
import com.mapper.core.model.IrStmt;
import com.mapper.core.model.IrVariable;
import com.mapper.core.model.MethodKey;
import com.mapper.core.model.StatementKind;
import com.mapper.core.model.VariableKind;
import soot.Body;
import soot.Local;
import soot.Unit;
import soot.Value;
import soot.ValueBox;
import soot.jimple.ArrayRef;
import soot.jimple.AssignStmt;
import soot.jimple.BinopExpr;
import soot.jimple.CastExpr;
import soot.jimple.ClassConstant;
import soot.jimple.Constant;
import soot.jimple.FieldRef;
import soot.jimple.IdentityStmt;
import soot.jimple.InstanceFieldRef;
import soot.jimple.InstanceInvokeExpr;
import soot.jimple.InstanceOfExpr;
import soot.jimple.InvokeExpr;
import soot.jimple.InvokeStmt;
import soot.jimple.LengthExpr;
import soot.jimple.NegExpr;
import soot.jimple.NewArrayExpr;
import soot.jimple.NewExpr;
import soot.jimple.NewMultiArrayExpr;
import soot.jimple.ParameterRef;
import soot.jimple.ReturnStmt;
import soot.jimple.SpecialInvokeExpr;
import soot.jimple.Stmt;
import soot.jimple.ThisRef;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

// converts a Soot Jimple Body into framework-agnostic IrMethod
final class SootIrExtractor {

    private static final Pattern SPLIT_SUFFIX_PATTERN = Pattern.compile("#\\d+(?:_\\d+)*$");

    private SootIrExtractor() {
    }

    static IrMethod extract(MethodKey key, int depth, Body body, boolean isSynthetic) {
        Map<String, MutableIrVar> vars = new LinkedHashMap<>();
        List<IrStmt> statements = new ArrayList<>();

        // pre-scan single-def constant and constant-cast temps (e.g. '$stack9 = ".asm"', '$i0 = (int) -1') so they act as literals
        Map<String, Integer> defCounts = new LinkedHashMap<>();
        Map<String, String> constCastCands = new LinkedHashMap<>();
        for (Unit unit : body.getUnits()) {
            if (unit instanceof AssignStmt assign && assign.getLeftOp() instanceof Local l) {
                String n = l.getName();
                defCounts.merge(n, 1, (a, b) -> (a == null ? 0 : a) + (b == null ? 0 : b));
                if (n.startsWith("$") && assign.getRightOp() instanceof CastExpr cast && cast.getOp() instanceof Constant c) {
                    constCastCands.put(n, formatConstantToken(c));
                } else if (n.startsWith("$") && assign.getRightOp() instanceof Constant c) {
                    constCastCands.put(n, formatConstantToken(c));
                } else {
                    constCastCands.remove(n);
                }
            }
        }
        Map<String, String> constCasts = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : constCastCands.entrySet()) {
            if (defCounts.getOrDefault(e.getKey(), 0) == 1) {
                constCasts.put(e.getKey(), e.getValue());
            }
        }

        // register all Jimple locals; '$' prefix marks Soot-generated stack temps
        for (Local local : body.getLocals()) {
            String rawName = local.getName();
            if (constCasts.containsKey(rawName)) {
                continue;
            }
            boolean isTemp = rawName.startsWith("$");
            VariableKind kind = isTemp ? VariableKind.TEMP : VariableKind.LOCAL;
            // Soot adds '#N' or '#N_M' when it splits one local variable into multiple Jimple variables
            String debugName = isTemp ? null : SPLIT_SUFFIX_PATTERN.matcher(rawName).replaceFirst("");
            vars.put(rawName, new MutableIrVar(rawName, local.getType().toString(), kind, -1, debugName));
        }

        // pre-scan constructor calls so 'new Foo(...)' carries its arguments
        Map<String, List<String>> ctorArgsByVar = new LinkedHashMap<>();
        for (Unit unit : body.getUnits()) {
            if (unit instanceof Stmt st && st.containsInvokeExpr()
                    && st.getInvokeExpr() instanceof SpecialInvokeExpr sie
                    && "<init>".equals(sie.getMethodRef().getName())
                    && sie.getBase() instanceof Local baseLocal
                    && sie.getArgCount() > 0) {
                List<String> args = new ArrayList<>(sie.getArgCount());
                for (Value arg : sie.getArgs()) {
                    String tok = operandToken(arg, new ArrayList<>(), constCasts);
                    if (tok == null) {
                        args.clear();
                        break;
                    }
                    args.add(tok);
                }
                if (!args.isEmpty()) {
                    ctorArgsByVar.putIfAbsent(baseLocal.getName(), args);
                }
            }
        }

        // walk units to record identity refs, assignments, void calls, def/use lines, and normalized expressions
        for (Unit unit : body.getUnits()) {
            int line = unit.getJavaSourceStartLineNumber();
            Stmt stmt = (Stmt) unit;

            if (stmt instanceof IdentityStmt id && id.getLeftOp() instanceof Local local) {
                handleIdentity(vars, local, id.getRightOp(), line);
                continue;
            }

            if (stmt instanceof AssignStmt assign) {
                if (assign.getLeftOp() instanceof Local l && constCasts.containsKey(l.getName())) {
                    continue;
                }
                handleAssign(vars, statements, assign, line, ctorArgsByVar, constCasts);
                continue;
            }

            if (stmt instanceof InvokeStmt invStmt) {
                InvokeExpr inv = invStmt.getInvokeExpr();
                List<String> rhsNames = new ArrayList<>();
                for (ValueBox vb : inv.getUseBoxes()) {
                    if (vb.getValue() instanceof Local ul && !constCasts.containsKey(ul.getName())) {
                        markUse(vars, ul.getName(), line);
                        rhsNames.add(ul.getName());
                    }
                }
                IrExpr callExpr = "<init>".equals(inv.getMethodRef().getName())
                        ? null
                        : extractCallExpr(inv, new ArrayList<>(), constCasts);
                statements.add(new IrStmt(line, StatementKind.CALL, null, rhsNames.stream().distinct().toList(), null, callExpr));
                continue;
            }

            if (stmt instanceof ReturnStmt ret && ret.getOp() instanceof Local rl) {
                markUse(vars, rl.getName(), line);
                statements.add(new IrStmt(line, StatementKind.RETURN, null, List.of(rl.getName()), null));
                continue;
            }

            for (ValueBox vb : stmt.getUseBoxes()) {
                if (vb.getValue() instanceof Local ul) {
                    markUse(vars, ul.getName(), line);
                }
            }
        }

        List<IrVariable> irVars = vars.values().stream()
                .map(mv -> new IrVariable(mv.name, mv.type, mv.kind, mv.paramIndex, mv.debugName, mv.firstLine()))
                .toList();

        return new IrMethod(key, depth, irVars, statements, body.toString(), isSynthetic);
    }

    private static void handleIdentity(Map<String, MutableIrVar> vars, Local local, Value right, int line) {
        MutableIrVar mv = vars.get(local.getName());
        if (mv == null) {
            return;
        }
        if (right instanceof ThisRef) {
            mv.kind = VariableKind.THIS;
        } else if (right instanceof ParameterRef pr) {
            mv.kind = VariableKind.PARAM;
            mv.paramIndex = pr.getIndex();
        }
        if (line > 0) {
            mv.defLines.add(line);
        }
    }

    private static void handleAssign(
            Map<String, MutableIrVar> vars,
            List<IrStmt> statements,
            AssignStmt assign,
            int line,
            Map<String, List<String>> ctorArgsByVar,
            Map<String, String> constCasts
    ) {
        String lhsName = assign.getLeftOp() instanceof Local l ? l.getName() : null;
        String fieldName = null;
        String ownerClass = null;
        StatementKind kind = StatementKind.ASSIGN;
        List<String> rhsNames = new ArrayList<>();
        IrExpr irExpr = null;

        // classify the right-hand side and emit a normalized IrExpr when applicable
        Value right = assign.getRightOp();
        if (right instanceof Local rl) {
            kind = StatementKind.COPY;
            if (!constCasts.containsKey(rl.getName())) {
                rhsNames.add(rl.getName());
            }
        } else if (right instanceof InstanceOfExpr ioe) {
            String op = operandToken(ioe.getOp(), rhsNames, constCasts);
            if (op != null) {
                irExpr = new IrExpr("instanceof", List.of(op, "#" + simpleTypeName(ioe.getCheckType().toString())));
            }
        } else if (right instanceof CastExpr cast) {
            kind = StatementKind.CAST;
            String op = operandToken(cast.getOp(), rhsNames, constCasts);
            if (op != null) {
                irExpr = new IrExpr("cast", List.of(op, "#" + simpleTypeName(cast.getCastType().toString())));
            }
        } else if (right instanceof NegExpr neg) {
            String op = operandToken(neg.getOp(), rhsNames, constCasts);
            if (op != null) {
                irExpr = new IrExpr("neg", List.of(op));
            }
        } else if (right instanceof NewExpr ne) {
            String typeName = "#" + simpleTypeName(ne.getType().toString());
            List<String> ctorArgs = lhsName == null ? null : ctorArgsByVar.get(lhsName);
            if (ctorArgs != null && !ctorArgs.isEmpty()) {
                List<String> operands = new ArrayList<>(1 + ctorArgs.size());
                operands.add(typeName);
                operands.addAll(ctorArgs);
                for (String op : operands) {
                    if (!op.startsWith("#")) {
                        rhsNames.add(op);
                    }
                }
                irExpr = new IrExpr("new", operands);
            } else {
                irExpr = new IrExpr("new", List.of(typeName));
            }
        } else if (right instanceof NewArrayExpr nae) {
            irExpr = new IrExpr("newarray", List.of("#" + simpleTypeName(nae.getBaseType().toString().replace("[]", ""))));
        } else if (right instanceof NewMultiArrayExpr nmae) {
            irExpr = new IrExpr("newarray", List.of("#" + simpleTypeName(nmae.getBaseType().toString().replace("[]", ""))));
        } else if (right instanceof BinopExpr bin) {
            String leftOp = operandToken(bin.getOp1(), rhsNames, constCasts);
            String rightOp = operandToken(bin.getOp2(), rhsNames, constCasts);
            if (leftOp != null && rightOp != null) {
                irExpr = new IrExpr(bin.getSymbol().trim(), List.of(leftOp, rightOp));
            }
        } else if (right instanceof LengthExpr len) {
            String arrOp = operandToken(len.getOp(), rhsNames, constCasts);
            if (arrOp != null) {
                irExpr = new IrExpr("len", List.of(arrOp));
            }
        } else if (right instanceof ArrayRef ar) {
            String arrOp = operandToken(ar.getBase(), rhsNames, constCasts);
            String idxOp = operandToken(ar.getIndex(), rhsNames, constCasts);
            if (arrOp != null && idxOp != null) {
                irExpr = new IrExpr("aload", List.of(arrOp, idxOp));
            }
        } else if (right instanceof FieldRef fr) {
            kind = StatementKind.FIELD_READ;
            fieldName = fr.getField().getName();
            ownerClass = fr.getFieldRef().declaringClass().getName();
            if (fr instanceof InstanceFieldRef ifr) {
                String baseOp = operandToken(ifr.getBase(), rhsNames, constCasts);
                if (baseOp != null) {
                    irExpr = new IrExpr("fget", List.of(baseOp, "#" + fieldName));
                }
            } else {
                String owner = simpleTypeName(fr.getFieldRef().declaringClass().getName());
                irExpr = new IrExpr("fget", List.of("#" + owner, "#" + fieldName));
            }
        } else if (right instanceof InvokeExpr inv) {
            kind = StatementKind.CALL;
            ownerClass = inv.getMethodRef().getDeclaringClass().getName();
            for (ValueBox vb : inv.getUseBoxes()) {
                if (vb.getValue() instanceof Local useLocal && !constCasts.containsKey(useLocal.getName())) {
                    rhsNames.add(useLocal.getName());
                }
            }
            irExpr = extractCallExpr(inv, rhsNames, constCasts);
        } else {
            for (ValueBox vb : right.getUseBoxes()) {
                if (vb.getValue() instanceof Local useLocal && !constCasts.containsKey(useLocal.getName())) {
                    rhsNames.add(useLocal.getName());
                }
            }
        }

        if (assign.getLeftOp() instanceof FieldRef lhsField) {
            kind = StatementKind.FIELD_WRITE;
            fieldName = lhsField.getField().getName();
        } else if (assign.getLeftOp() instanceof ArrayRef lhsArr) {
            String arrOp = operandToken(lhsArr.getBase(), rhsNames, constCasts);
            String idxOp = operandToken(lhsArr.getIndex(), rhsNames, constCasts);
            String valOp = operandToken(right, rhsNames, constCasts);
            if (arrOp != null && idxOp != null && valOp != null) {
                irExpr = new IrExpr("astore", List.of(arrOp, idxOp, valOp));
            }
        }

        if (lhsName != null && vars.containsKey(lhsName) && line > 0) {
            vars.get(lhsName).defLines.add(line);
        }
        rhsNames.forEach(rhs -> markUse(vars, rhs, line));
        statements.add(new IrStmt(line, kind, lhsName, rhsNames.stream().distinct().toList(), fieldName, irExpr, ownerClass));
    }

    // builds a simple 'call' expression record for instance or static method calls
    private static IrExpr extractCallExpr(InvokeExpr inv, List<String> rhsNames, Map<String, String> constCasts) {
        List<String> operands = new ArrayList<>();
        if (inv instanceof InstanceInvokeExpr iie) {
            String base = operandToken(iie.getBase(), rhsNames, constCasts);
            if (base == null) {
                return null;
            }
            operands.add(base);
        } else {
            operands.add("#" + simpleTypeName(inv.getMethodRef().getDeclaringClass().getName()));
        }
        operands.add("#" + inv.getMethodRef().getName());
        for (Value arg : inv.getArgs()) {
            String argOp = operandToken(arg, rhsNames, constCasts);
            if (argOp == null) {
                return null;
            }
            operands.add(argOp);
        }
        return new IrExpr("call", operands);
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

    // formats a Jimple operand as a variable name or '#literal' token
    private static String operandToken(Value value, List<String> rhsNames, Map<String, String> constCasts) {
        if (value instanceof Local local) {
            String constLit = constCasts.get(local.getName());
            if (constLit != null) {
                return constLit;
            }
            rhsNames.add(local.getName());
            return local.getName();
        }
        if (value instanceof Constant c) {
            return formatConstantToken(c);
        }
        return null;
    }

    private static String formatConstantToken(Constant c) {
        if (c instanceof ClassConstant cc) {
            String desc = cc.getValue();
            if (desc.startsWith("L") && desc.endsWith(";")) {
                desc = desc.substring(1, desc.length() - 1);
            }
            return "#" + simpleTypeName(desc.replace('/', '.')) + ".class";
        }
        return "#" + c.toString().trim();
    }

    private static void markUse(Map<String, MutableIrVar> vars, String name, int line) {
        if (vars.containsKey(name) && line > 0) {
            vars.get(name).useLines.add(line);
        }
    }

    private static final class MutableIrVar {
        final String name;
        final String type;
        VariableKind kind;
        int paramIndex;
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
