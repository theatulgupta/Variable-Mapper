package com.mapper.core.matching.rules;

import com.mapper.core.matching.MappingRule;
import com.mapper.core.matching.MatchContext;
import com.mapper.core.matching.RuleResult;
import com.mapper.core.model.IrMethod;
import com.mapper.core.model.IrStmt;
import com.mapper.core.model.IrVariable;
import com.mapper.core.model.SourceStmt;
import com.mapper.core.model.SourceVariable;
import com.mapper.core.model.StatementKind;
import com.mapper.core.model.VariableKind;
import com.mapper.core.util.TypeNames;

import java.util.List;
import java.util.regex.Pattern;

// matches LHS assignment target using exact/span line, type compatibility, and same-line order
public class StatementOrderRule implements MappingRule {

    private static final Pattern WALA_VAR_PATTERN = Pattern.compile("v\\d+");

    @Override
    public String name() {
        return "STATEMENT_ORDER";
    }

    @Override
    public RuleResult tryMatch(MatchContext context) {
        if (context.line() <= 0) {
            return RuleResult.noMatch("no source line available");
        }

        String irName = context.irVariable().name();
        List<IrStmt> irAssigns = context.ir().statementsAt(context.line()).stream()
                .filter(st -> isAssignmentLike(st.kind()) && st.targetVar() != null)
                .toList();

        int irIndex = -1;
        for (int i = 0; i < irAssigns.size(); i++) {
            if (irName.equals(irAssigns.get(i).targetVar())) {
                irIndex = i;
                break;
            }
        }
        if (irIndex < 0) {
            return RuleResult.noMatch("variable is not assigned at line " + context.line());
        }

        List<SourceStmt> srcStmts = context.source().statementsAt(context.line()).stream()
                .filter(st -> isAssignmentLike(st.kind()) && st.targetVar() != null)
                .toList();

        List<String> srcLhs = srcStmts.stream()
                .map(SourceStmt::targetVar)
                .distinct()
                .sorted()
                .toList();

        if (srcLhs.isEmpty()) {
            return RuleResult.noMatch("no source assignment target at line " + context.line());
        }

        if (srcLhs.size() == 1) {
            // do not map intermediate argument/sub-expression/receiver temps onto the final LHS receiver
            IrStmt currentStmt = irAssigns.get(irIndex);
            SourceStmt onlySrc = srcStmts.get(0);
            boolean tempLike = isTempLike(context.irVariable());
            boolean isArrayAlloc = currentStmt.expr() != null && "newarray".equals(currentStmt.expr().op());
            boolean isExprValue = currentStmt.expr() != null
                    && ("len".equals(currentStmt.expr().op()) || "aload".equals(currentStmt.expr().op()));
            // let ExpressionRule handle array-length and array-load temps when consumed or on call/array-store lines
            if (tempLike && isExprValue && (onlySrc.kind() == StatementKind.CALL
                    || isConsumedByAnotherAssignAtLine(irName, context.ir().statementsAt(context.line()))
                    || isConsumedInMultiLineSpan(irName, context.ir(), context.line(), onlySrc.startLine(), onlySrc.endLine())
                    || isConsumedByArrayStoreAtLine(irName, context))) {
                return RuleResult.noMatch("expression temp belongs to ExpressionRule at line " + context.line());
            }
            // skip newarray temps that are only passed as arguments to a constructor or call on this line
            if (tempLike && isArrayAlloc && isPassedToCallArgAtLine(irName, context.ir().statementsAt(context.line()))) {
                return RuleResult.noMatch("array temp passed as call or constructor argument at line " + context.line());
            }
            // exempt remaining array allocations for true array initializers (never when passed as a call arg in the span)
            boolean passedToCallInSpan = isPassedToCallArgInSpan(irName, context.ir(), context.line(), onlySrc.startLine(), onlySrc.endLine());
            boolean exemptArrayInit = isArrayAlloc && !passedToCallInSpan && onlySrc.kind() != StatementKind.CALL;
            boolean isIntermediateFeed = !exemptArrayInit
                    && tempLike
                    && (isConsumedByAnotherAssignAtLine(irName, context.ir().statementsAt(context.line()))
                        || isConsumedInMultiLineSpan(irName, context.ir(), context.line(), onlySrc.startLine(), onlySrc.endLine()));
            if (isIntermediateFeed) {
                return RuleResult.noMatch("intermediate temp feeds a later assignment/call at line " + context.line());
            }
            // skip any temp (including load_metadata) when it only populates an array-initializer receiver
            String srcName = onlySrc.targetVar();
            if (tempLike && !isArrayAlloc && isConsumedByArrayStoreAtLine(irName, context)) {
                return RuleResult.noMatch("array-element expression temp belongs to ExpressionRule at line " + context.line());
            }
            // reject mismatched primitive vs reference types (preferring innermost local over shadowed field)
            String irType = context.irVariable().type();
            if (irType != null && !irType.isBlank()) {
                List<SourceVariable> scoped = context.source().findByNameInScope(srcName, context.line());
                boolean hasIncompatibleType = !scoped.isEmpty()
                        && scoped.stream().allMatch(v -> isPrimitive(v.type()) != isPrimitive(irType));
                if (hasIncompatibleType) {
                    return RuleResult.noMatch("type mismatch between IR '" + irType + "' and source '" + srcName + "'");
                }
            }
            return RuleResult.matched(srcName, "unique assignment LHS at line " + context.line());
        }

        // narrow by declared type when multiple assignments share the same line
        String irType = context.irVariable().type();
        List<String> byType = (irType == null || irType.isBlank()) ? List.of() : srcLhs.stream()
                .filter(name -> context.source().findByNameInScope(name, context.line()).stream()
                        .anyMatch(v -> TypeNames.sameSimpleType(v.type(), irType)))
                .toList();
        if (byType.size() == 1) {
            return RuleResult.matched(byType.get(0), "unique type-compatible assignment LHS at line " + context.line());
        }

        // disambiguate multi-decl lines (e.g. int a = ..., b = ..., c = ...) when IR and source counts align and types match
        if (irAssigns.size() == srcStmts.size() && irIndex < srcStmts.size()) {
            String candidate = srcStmts.get(irIndex).targetVar();
            boolean typeOk = irType == null || irType.isBlank();
            if (!typeOk) {
                List<SourceVariable> scoped = context.source().findByNameInScope(candidate, context.line());
                typeOk = scoped.isEmpty()
                        || scoped.stream().anyMatch(v -> isPrimitive(v.type()) == isPrimitive(irType));
            }
            if (typeOk) {
                return RuleResult.matched(candidate, "matched same-line statement order index " + irIndex);
            }
        }

        return RuleResult.ambiguous(srcLhs, "multiple source assignment targets at line " + context.line());
    }

    private boolean isPrimitive(String type) {
        if (type == null || type.isBlank()) {
            return false;
        }
        return switch (type) {
            case "boolean", "byte", "short", "char", "int", "long", "float", "double" -> true;
            default -> false;
        };
    }

    private boolean isTempLike(IrVariable irVar) {
        String name = irVar.name();
        return irVar.kind() == VariableKind.TEMP
                || name.startsWith("$")
                || name.startsWith("temp$")
                || name.startsWith("%")
                || WALA_VAR_PATTERN.matcher(name).matches();
    }

    // checks whether this temp is passed as an argument to a call or constructor on the same line
    private boolean isPassedToCallArgAtLine(String varName, List<IrStmt> allAtLine) {
        for (IrStmt stmt : allAtLine) {
            if (stmt.kind() == StatementKind.CALL && stmt.readVars().contains(varName)) {
                return true;
            }
        }
        return false;
    }

    // checks whether this temp is passed as an argument to a call anywhere in the statement's line span
    private boolean isPassedToCallArgInSpan(String varName, IrMethod ir, int currentLine, int spanStart, int spanEnd) {
        int lo = Math.min(currentLine, spanStart > 0 ? spanStart : currentLine);
        int hi = Math.max(currentLine, spanEnd > 0 ? spanEnd : currentLine);
        return ir.statementsInRange(lo, hi).stream()
                .filter(st -> st.kind() == StatementKind.CALL)
                .anyMatch(st -> st.readVars().contains(varName));
    }

    // checks whether this temp feeds any later statement on the same line (including field reads)
    private boolean isConsumedByAnotherAssignAtLine(String varName, List<IrStmt> allAtLine) {
        for (IrStmt stmt : allAtLine) {
            if (stmt.targetVar() != null && !stmt.targetVar().equals(varName) && stmt.readVars().contains(varName)) {
                return true;
            }
        }
        return false;
    }

    // catches multi-line call arguments or fluent receivers consumed anywhere in the same statement span
    private boolean isConsumedInMultiLineSpan(String varName, IrMethod ir, int currentLine, int spanStart, int spanEnd) {
        if (spanEnd <= spanStart) {
            return false;
        }
        return ir.statementsInRange(spanStart, spanEnd).stream()
                .filter(st -> st.line() != currentLine)
                .anyMatch(st -> st.targetVar() != null && !st.targetVar().equals(varName) && st.readVars().contains(varName));
    }

    // array element stores (arr[i] = temp) have targetVar == null and should match temp via ExpressionRule
    private boolean isConsumedByArrayStoreAtLine(String varName, MatchContext context) {
        return context.ir().statementsAt(context.line()).stream()
                .anyMatch(st -> st.targetVar() == null
                        && st.expr() != null
                        && "astore".equals(st.expr().op())
                        && st.expr().operands().size() >= 3
                        && varName.equals(st.expr().operands().get(2)));
    }

    private boolean isAssignmentLike(StatementKind kind) {
        return kind == StatementKind.ASSIGN || kind == StatementKind.COPY || kind == StatementKind.CAST || kind == StatementKind.CALL;
    }
}
