package com.mapper.wala;

import com.ibm.wala.classLoader.IBytecodeMethod;
import com.ibm.wala.classLoader.IMethod;
import com.ibm.wala.shrike.shrikeBT.IBinaryOpInstruction;
import com.ibm.wala.shrike.shrikeBT.IShiftInstruction;
import com.ibm.wala.shrike.shrikeBT.IUnaryOpInstruction;
import com.ibm.wala.ssa.IR;
import com.ibm.wala.ssa.ISSABasicBlock;
import com.ibm.wala.ssa.SSAArrayLengthInstruction;
import com.ibm.wala.ssa.SSAArrayLoadInstruction;
import com.ibm.wala.ssa.SSAArrayStoreInstruction;
import com.ibm.wala.ssa.SSABinaryOpInstruction;
import com.ibm.wala.ssa.SSACFG;
import com.ibm.wala.ssa.SSACheckCastInstruction;
import com.ibm.wala.ssa.SSAConversionInstruction;
import com.ibm.wala.ssa.SSAGetCaughtExceptionInstruction;
import com.ibm.wala.ssa.SSAGetInstruction;
import com.ibm.wala.ssa.SSAInstanceofInstruction;
import com.ibm.wala.ssa.SSAInstruction;
import com.ibm.wala.ssa.SSAInvokeInstruction;
import com.ibm.wala.ssa.SSALoadMetadataInstruction;
import com.ibm.wala.ssa.SSANewInstruction;
import com.ibm.wala.ssa.SSAPhiInstruction;
import com.ibm.wala.ssa.SSAPutInstruction;
import com.ibm.wala.ssa.SSAReturnInstruction;
import com.ibm.wala.ssa.SSAUnaryOpInstruction;
import com.ibm.wala.ssa.SymbolTable;
import com.ibm.wala.types.TypeReference;
import com.mapper.core.model.IrExpr;
import com.mapper.core.model.IrMethod;
import com.mapper.core.model.IrStmt;
import com.mapper.core.model.IrVariable;
import com.mapper.core.model.MethodKey;
import com.mapper.core.model.StatementKind;
import com.mapper.core.model.VariableKind;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

// converts a WALA SSA IR into framework-agnostic IrMethod
final class WalaIrExtractor {

    private WalaIrExtractor() {
    }

    static IrMethod extract(MethodKey key, int depth, IMethod method, IR ir) {
        Map<Integer, MutableIrVar> vars = new LinkedHashMap<>();
        List<IrStmt> statements = new ArrayList<>();

        // register formal parameters (slot 0 is 'this' for instance methods)
        int paramCount = method.getNumberOfParameters();
        for (int p = 0; p < paramCount; p++) {
            int vn = ir.getParameter(p);
            VariableKind kind = (!method.isStatic() && p == 0) ? VariableKind.THIS : VariableKind.PARAM;
            int logicalIndex = method.isStatic() ? p : p - 1;
            String type = WalaTypeUtils.toJavaType(method.getParameterType(p));
            String debugName = lookupLocalName(ir, 0, vn);
            vars.put(vn, new MutableIrVar("v" + vn, type, kind, logicalIndex, debugName));
        }

        // scan ahead once to attach constructor arguments to matching 'new' instructions
        // and remember class literal temps (e.g. Measurable.class) emitted as load_metadata
        SSAInstruction[] instructions = ir.getInstructions();
        Map<Integer, String> classLiterals = new LinkedHashMap<>();
        for (SSAInstruction inst : instructions) {
            if (inst instanceof SSALoadMetadataInstruction meta && meta.hasDef()
                    && meta.getToken() instanceof TypeReference tr) {
                classLiterals.put(meta.getDef(), simpleTypeName(tr.getName().toString()) + ".class");
            }
        }
        Map<Integer, List<String>> ctorArgsByVn = new LinkedHashMap<>();
        for (SSAInstruction inst : instructions) {
            if (inst instanceof SSAInvokeInstruction inv && inv.isSpecial()
                    && "<init>".equals(inv.getDeclaredTarget().getName().toString())
                    && inv.getNumberOfUses() > 1) {
                int receiverVn = inv.getUse(0);
                List<String> args = new ArrayList<>(inv.getNumberOfUses() - 1);
                for (int u = 1; u < inv.getNumberOfUses(); u++) {
                    args.add(operandToken(ir.getSymbolTable(), inv.getUse(u), classLiterals));
                }
                ctorArgsByVn.putIfAbsent(receiverVn, args);
            }
        }

        // register SSAPhiInstruction definitions (WALA omits phis from ir.getInstructions())
        Iterator<? extends SSAInstruction> phiIter = ir.iteratePhis();
        while (phiIter.hasNext()) {
            if (!(phiIter.next() instanceof SSAPhiInstruction phi) || !phi.hasDef()) {
                continue;
            }
            int def = phi.getDef();
            if (vars.containsKey(def)) {
                continue;
            }
            String debugName = lookupPhiLocalName(ir, instructions, def);
            String inferredType = inferDefType(phi, vars, ir.getSymbolTable());
            MutableIrVar mv = new MutableIrVar("v" + def, inferredType,
                    debugName != null ? VariableKind.LOCAL : VariableKind.TEMP, -1, debugName);
            vars.put(def, mv);
        }

        // register SSAGetCaughtExceptionInstruction definitions (omitted from ir.getInstructions())
        Iterator<SSAInstruction> catchIter = ir.iterateCatchInstructions();
        while (catchIter.hasNext()) {
            if (!(catchIter.next() instanceof SSAGetCaughtExceptionInstruction caught) || !caught.hasDef()) {
                continue;
            }
            int def = caught.getDef();
            if (vars.containsKey(def)) {
                continue;
            }
            String debugName = lookupPhiLocalName(ir, instructions, def);
            MutableIrVar mv = new MutableIrVar("v" + def, "java.lang.Throwable",
                    debugName != null ? VariableKind.LOCAL : VariableKind.TEMP, -1, debugName);
            int catchLine = lookupCatchLine(method, ir, caught);
            if (catchLine > 0) {
                mv.defLines.add(catchLine);
            }
            vars.put(def, mv);
        }

        // walk SSA instructions to record defs, uses, statement kinds, and normalized expressions
        for (int i = 0; i < instructions.length; i++) {
            SSAInstruction inst = instructions[i];
            if (inst == null) {
                continue;
            }
            int line = lookupLine(method, i);
            String lhsName = null;
            List<String> rhsNames = new ArrayList<>();
            StatementKind kind = StatementKind.ASSIGN;
            String fieldName = null;
            String ownerClass = null;

            if (inst.hasDef()) {
                int def = inst.getDef();
                String debugName = lookupLocalName(ir, i, def);
                String inferredType = inferDefType(inst, vars, ir.getSymbolTable());
                MutableIrVar mv = vars.computeIfAbsent(
                        def,
                        vn -> new MutableIrVar("v" + vn, inferredType, debugName != null ? VariableKind.LOCAL : VariableKind.TEMP, -1, debugName)
                );
                if (line > 0) {
                    mv.defLines.add(line);
                }
                lhsName = mv.name;
            }

            for (int u = 0; u < inst.getNumberOfUses(); u++) {
                int useVn = inst.getUse(u);
                MutableIrVar mv = vars.get(useVn);
                if (mv != null) {
                    if (line > 0) {
                        mv.useLines.add(line);
                    }
                    // recover JVM LocalVariableTable names that appear at reads after the def instruction
                    if (mv.debugName == null) {
                        String useDebugName = lookupLocalName(ir, i, useVn);
                        if (useDebugName != null) {
                            mv.debugName = useDebugName;
                            if (mv.kind == VariableKind.TEMP) {
                                mv.kind = VariableKind.LOCAL;
                            }
                        }
                    }
                    rhsNames.add(mv.name);
                }
            }

            if (inst instanceof SSAGetInstruction get) {
                kind = StatementKind.FIELD_READ;
                fieldName = get.getDeclaredField().getName().toString();
                ownerClass = normalizeClassName(get.getDeclaredField().getDeclaringClass().getName().toString());
            } else if (inst instanceof SSAPutInstruction put) {
                kind = StatementKind.FIELD_WRITE;
                fieldName = put.getDeclaredField().getName().toString();
            } else if (inst instanceof SSAInvokeInstruction inv) {
                kind = StatementKind.CALL;
                ownerClass = normalizeClassName(inv.getDeclaredTarget().getDeclaringClass().getName().toString());
            } else if (inst instanceof SSACheckCastInstruction || inst instanceof SSAConversionInstruction) {
                kind = StatementKind.CAST;
            } else if (inst instanceof SSAPhiInstruction) {
                kind = StatementKind.PHI;
            } else if (inst instanceof SSAReturnInstruction) {
                kind = StatementKind.RETURN;
            }

            IrExpr irExpr = extractExpr(inst, ir.getSymbolTable(), ctorArgsByVn, classLiterals);
            statements.add(new IrStmt(line, kind, lhsName, rhsNames.stream().distinct().toList(), fieldName, irExpr, ownerClass));
        }

        // emit IrStmt entries for all SSAPhiInstruction nodes now that all instruction variables exist
        Iterator<? extends SSAInstruction> phiStmtIter = ir.iteratePhis();
        while (phiStmtIter.hasNext()) {
            if (!(phiStmtIter.next() instanceof SSAPhiInstruction phi) || !phi.hasDef()) {
                continue;
            }
            int def = phi.getDef();
            MutableIrVar defVar = vars.get(def);
            if (defVar == null) {
                continue;
            }
            if (defVar.type == null || defVar.type.isBlank()) {
                defVar.type = inferDefType(phi, vars, ir.getSymbolTable());
            }
            List<String> rhsNames = new ArrayList<>();
            List<String> exprOps = new ArrayList<>();
            for (int u = 0; u < phi.getNumberOfUses(); u++) {
                int useVn = phi.getUse(u);
                if (useVn <= 0) {
                    continue;
                }
                exprOps.add(operandToken(ir.getSymbolTable(), useVn));
                MutableIrVar useVar = vars.get(useVn);
                if (useVar != null) {
                    rhsNames.add(useVar.name);
                }
            }
            int phiLine = defVar.firstLine();
            if (phiLine <= 0) {
                for (int u = 0; u < phi.getNumberOfUses(); u++) {
                    MutableIrVar useVar = vars.get(phi.getUse(u));
                    if (useVar != null && useVar.firstLine() > 0) {
                        phiLine = useVar.firstLine();
                        break;
                    }
                }
            }
            statements.add(new IrStmt(phiLine, StatementKind.PHI, defVar.name,
                    rhsNames.stream().distinct().toList(), null,
                    new IrExpr("phi", exprOps)));
        }

        List<IrVariable> irVars = vars.values().stream()
                .map(mv -> new IrVariable(mv.name, mv.type, mv.kind, mv.paramIndex, mv.debugName, mv.firstLine()))
                .toList();

        return new IrMethod(key, depth, irVars, statements, ir.toString(), method.isSynthetic() || method.isBridge());
    }

    // builds a normalized IrExpr so ExpressionRule can match WALA SSA ops against source AST
    private static IrExpr extractExpr(
            SSAInstruction inst,
            SymbolTable sym,
            Map<Integer, List<String>> ctorArgsByVn,
            Map<Integer, String> classLiterals
    ) {
        if (inst instanceof SSALoadMetadataInstruction meta && meta.getToken() instanceof TypeReference tr) {
            return new IrExpr("class", List.of("#" + simpleTypeName(tr.getName().toString()) + ".class"));
        }
        if (inst instanceof SSANewInstruction neu) {
            if (neu.getConcreteType().isArrayType()) {
                String elem = WalaTypeUtils.toJavaType(neu.getConcreteType().getInnermostElementType());
                return new IrExpr("newarray", List.of("#" + simpleTypeName(elem)));
            }
            String typeName = "#" + simpleTypeName(neu.getConcreteType().getName().toString());
            List<String> ctorArgs = ctorArgsByVn.get(neu.getDef());
            if (ctorArgs != null && !ctorArgs.isEmpty()) {
                List<String> operands = new ArrayList<>(1 + ctorArgs.size());
                operands.add(typeName);
                operands.addAll(ctorArgs);
                return new IrExpr("new", operands);
            }
            return new IrExpr("new", List.of(typeName));
        }
        if (inst instanceof SSAUnaryOpInstruction un && un.getNumberOfUses() >= 1) {
            String op = (un.getOpcode() == IUnaryOpInstruction.Operator.NEG) ? "neg" : "~";
            return new IrExpr(op, List.of(operandToken(sym, un.getUse(0))));
        }
        if (inst instanceof SSAInstanceofInstruction iof && iof.getNumberOfUses() >= 1) {
            String target = simpleTypeName(iof.getCheckedType().getName().toString());
            return new IrExpr("instanceof", List.of(operandToken(sym, iof.getUse(0), classLiterals), "#" + target));
        }
        if (inst instanceof SSACheckCastInstruction cast && cast.getNumberOfUses() >= 1 && cast.getDeclaredResultTypes().length > 0) {
            String target = simpleTypeName(cast.getDeclaredResultTypes()[0].getName().toString());
            return new IrExpr("cast", List.of(operandToken(sym, cast.getUse(0), classLiterals), "#" + target));
        }
        if (inst instanceof SSAConversionInstruction conv && conv.getNumberOfUses() >= 1) {
            String target = WalaTypeUtils.toJavaType(conv.getToType());
            return new IrExpr("cast", List.of(operandToken(sym, conv.getUse(0), classLiterals), "#" + target));
        }
        if (inst instanceof SSAInvokeInstruction inv
                && !"<init>".equals(inv.getDeclaredTarget().getName().toString())) {
            List<String> operands = new ArrayList<>();
            int argStart = 0;
            if (!inv.isStatic() && inv.getNumberOfUses() >= 1) {
                operands.add(operandToken(sym, inv.getUse(0), classLiterals));
                argStart = 1;
            } else {
                operands.add("#" + simpleTypeName(inv.getDeclaredTarget().getDeclaringClass().getName().toString()));
            }
            operands.add("#" + inv.getDeclaredTarget().getName());
            for (int u = argStart; u < inv.getNumberOfUses(); u++) {
                operands.add(operandToken(sym, inv.getUse(u), classLiterals));
            }
            return new IrExpr("call", operands);
        }
        if (inst instanceof SSABinaryOpInstruction bin && bin.getNumberOfUses() >= 2) {
            String op = binarySymbol(bin.getOperator());
            if (op != null) {
                return new IrExpr(op, List.of(operandToken(sym, bin.getUse(0)), operandToken(sym, bin.getUse(1))));
            }
        }
        if (inst instanceof SSAGetInstruction get) {
            String fieldName = get.getDeclaredField().getName().toString();
            if (!get.isStatic()) {
                return new IrExpr("fget", List.of(operandToken(sym, get.getRef()), "#" + fieldName));
            }
            String owner = simpleTypeName(get.getDeclaredField().getDeclaringClass().getName().toString());
            return new IrExpr("fget", List.of("#" + owner, "#" + fieldName));
        }
        if (inst instanceof SSAArrayLengthInstruction len) {
            return new IrExpr("len", List.of(operandToken(sym, len.getArrayRef())));
        }
        if (inst instanceof SSAArrayLoadInstruction load) {
            return new IrExpr("aload", List.of(
                    operandToken(sym, load.getArrayRef(), classLiterals),
                    operandToken(sym, load.getIndex(), classLiterals)
            ));
        }
        if (inst instanceof SSAArrayStoreInstruction store) {
            return new IrExpr("astore", List.of(
                    operandToken(sym, store.getArrayRef(), classLiterals),
                    operandToken(sym, store.getIndex(), classLiterals),
                    operandToken(sym, store.getValue(), classLiterals)
            ));
        }
        return null;
    }

    // finds the source line of a caught-exception instruction via its CFG handler block
    private static int lookupCatchLine(IMethod method, IR ir, SSAGetCaughtExceptionInstruction caught) {
        if (!(method instanceof IBytecodeMethod<?> bm)) {
            return -1;
        }
        try {
            for (ISSABasicBlock bb : ir.getControlFlowGraph()) {
                if (bb instanceof SSACFG.ExceptionHandlerBasicBlock eh && caught.equals(eh.getCatchInstruction())) {
                    int firstIdx = bb.getFirstInstructionIndex();
                    if (firstIdx >= 0) {
                        int bcIndex = bm.getBytecodeIndex(firstIdx);
                        if (bcIndex >= 0) {
                            return bm.getLineNumber(bcIndex);
                        }
                    }
                }
            }
        } catch (Exception ignored) {
            return -1;
        }
        return -1;
    }

    // infers the result type of a WALA SSA instruction so type checks and tie-breakers work on temps
    private static String inferDefType(SSAInstruction inst, Map<Integer, MutableIrVar> vars, SymbolTable sym) {
        if (inst instanceof SSAGetInstruction get) {
            return WalaTypeUtils.toJavaType(get.getDeclaredFieldType());
        }
        if (inst instanceof SSAInvokeInstruction inv) {
            return WalaTypeUtils.toJavaType(inv.getDeclaredResultType());
        }
        if (inst instanceof SSACheckCastInstruction cast && cast.getDeclaredResultTypes().length > 0) {
            return WalaTypeUtils.toJavaType(cast.getDeclaredResultTypes()[0]);
        }
        if (inst instanceof SSAConversionInstruction conv) {
            return WalaTypeUtils.toJavaType(conv.getToType());
        }
        if (inst instanceof SSAArrayLoadInstruction load) {
            return WalaTypeUtils.toJavaType(load.getElementType());
        }
        if (inst instanceof SSAArrayLengthInstruction) {
            return "int";
        }
        if (inst instanceof SSAInstanceofInstruction) {
            return "boolean";
        }
        if (inst instanceof SSANewInstruction neu) {
            return WalaTypeUtils.toJavaType(neu.getConcreteType());
        }
        if (inst instanceof SSAUnaryOpInstruction un && un.getNumberOfUses() >= 1) {
            return operandType(un.getUse(0), vars, sym);
        }
        if (inst instanceof SSAPhiInstruction phi && phi.getNumberOfUses() >= 1) {
            for (int u = 0; u < phi.getNumberOfUses(); u++) {
                String t = operandType(phi.getUse(u), vars, sym);
                if (!t.isEmpty()) {
                    return t;
                }
            }
        }
        if (inst instanceof SSABinaryOpInstruction bin && bin.getNumberOfUses() >= 2) {
            String t1 = operandType(bin.getUse(0), vars, sym);
            String t2 = operandType(bin.getUse(1), vars, sym);
            if ("double".equals(t1) || "double".equals(t2)) {
                return "double";
            }
            if ("float".equals(t1) || "float".equals(t2)) {
                return "float";
            }
            if (bin.getOperator() instanceof IShiftInstruction) {
                return "long".equals(t1) ? "long" : "int";
            }
            if ("long".equals(t1) || "long".equals(t2)) {
                return "long";
            }
            if (bin.mayBeIntegerOp()) {
                return "int";
            }
        }
        return "";
    }

    private static String operandType(int vn, Map<Integer, MutableIrVar> vars, SymbolTable sym) {
        if (vn <= 0) {
            return "";
        }
        MutableIrVar mv = vars.get(vn);
        if (mv != null && mv.type != null && !mv.type.isBlank()) {
            return mv.type;
        }
        if (sym.isConstant(vn)) {
            if (sym.isDoubleConstant(vn)) return "double";
            if (sym.isFloatConstant(vn)) return "float";
            if (sym.isLongConstant(vn)) return "long";
            if (sym.isIntegerConstant(vn)) return "int";
            if (sym.isStringConstant(vn)) return "java.lang.String";
        }
        return "";
    }

    private static String normalizeClassName(String raw) {
        String s = raw == null ? "" : raw.trim().replace('/', '.');
        if (s.startsWith("L")) {
            s = s.substring(1);
        }
        if (s.endsWith(";")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    private static String simpleTypeName(String raw) {
        int slash = raw.lastIndexOf('/');
        String s = slash >= 0 ? raw.substring(slash + 1) : raw;
        if (s.endsWith(";")) {
            s = s.substring(0, s.length() - 1);
        }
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

    private static String operandToken(SymbolTable sym, int vn, Map<Integer, String> classLiterals) {
        String cls = classLiterals.get(vn);
        if (cls != null) {
            return "#" + cls;
        }
        return operandToken(sym, vn);
    }

    private static String operandToken(SymbolTable sym, int vn) {
        return sym.isConstant(vn) ? "#" + sym.getConstantValue(vn) : "v" + vn;
    }

    private static String binarySymbol(IBinaryOpInstruction.IOperator operator) {
        if (operator == IBinaryOpInstruction.Operator.ADD) return "+";
        if (operator == IBinaryOpInstruction.Operator.SUB) return "-";
        if (operator == IBinaryOpInstruction.Operator.MUL) return "*";
        if (operator == IBinaryOpInstruction.Operator.DIV) return "/";
        if (operator == IBinaryOpInstruction.Operator.REM) return "%";
        if (operator == IBinaryOpInstruction.Operator.AND) return "&";
        if (operator == IBinaryOpInstruction.Operator.OR) return "|";
        if (operator == IBinaryOpInstruction.Operator.XOR) return "^";
        if (operator == IShiftInstruction.Operator.SHL) return "<<";
        if (operator == IShiftInstruction.Operator.SHR) return ">>";
        if (operator == IShiftInstruction.Operator.USHR) return ">>>";
        return null;
    }

    // maps WALA bytecode instruction index back to the Java source line number
    private static int lookupLine(IMethod method, int instructionIndex) {
        if (method instanceof IBytecodeMethod<?> bm) {
            try {
                int bcIndex = bm.getBytecodeIndex(instructionIndex);
                if (bcIndex >= 0) {
                    return bm.getLineNumber(bcIndex);
                }
            } catch (Exception ignored) {
                return -1;
            }
        }
        return -1;
    }

    // reads the original variable name for a phi value number from its first instruction that has debug metadata
    private static String lookupPhiLocalName(IR ir, SSAInstruction[] instructions, int valueNumber) {
        for (int i = 0; i < instructions.length; i++) {
            if (instructions[i] == null) {
                continue;
            }
            String found = lookupLocalName(ir, i, valueNumber);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    // reads the original variable name for a value number when debug info is present
    private static String lookupLocalName(IR ir, int instructionIndex, int valueNumber) {
        try {
            String[] names = ir.getLocalNames(instructionIndex, valueNumber);
            if (names != null && names.length > 0 && names[0] != null && !names[0].isBlank()) {
                return names[0];
            }
        } catch (Exception ignored) {
            return null;
        }
        return null;
    }

    private static final class MutableIrVar {
        final String name;
        String type;
        VariableKind kind;
        final int paramIndex;
        String debugName;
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
