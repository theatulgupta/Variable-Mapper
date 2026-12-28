package com.mapper.core.matching.rules;

import com.mapper.core.matching.MappingRule;
import com.mapper.core.matching.MatchContext;
import com.mapper.core.matching.RuleResult;
import com.mapper.core.model.IrStmt;
import com.mapper.core.model.StatementKind;

import java.util.List;
import java.util.Objects;

// carries already known variable matches across simple copies, casts, and phi joins
public class CopyPropagationRule implements MappingRule {

    @Override
    public String name() {
        return "COPY_PROPAGATION";
    }

    @Override
    public RuleResult tryMatch(MatchContext context) {
        String irName = context.irVariable().name();
        List<IrStmt> copyStmts = context.ir().defsOf(irName).stream()
                .filter(st -> st.kind() == StatementKind.COPY
                        || st.kind() == StatementKind.CAST
                        || st.kind() == StatementKind.PHI)
                .toList();

        if (copyStmts.isEmpty()) {
            return RuleResult.noMatch("no copy, cast, or phi definition found");
        }

        // do not propagate a PHI node while any non-constant incoming variable is still unmapped
        boolean hasUnmappedPhiOperand = copyStmts.stream()
                .filter(st -> st.kind() == StatementKind.PHI)
                .flatMap(st -> st.readVars().stream())
                .anyMatch(rhs -> !context.knownMappings().containsKey(rhs));
        if (hasUnmappedPhiOperand) {
            return RuleResult.noMatch("RHS variables do not have proven mappings yet");
        }

        List<String> resolved = copyStmts.stream()
                .flatMap(st -> st.readVars().stream())
                .map(rhs -> context.knownMappings().get(rhs))
                .filter(Objects::nonNull)
                .distinct()
                .sorted()
                .toList();

        if (resolved.size() == 1) {
            String target = resolved.get(0);
            // do not propagate a compound expression string onto a named local variable with a different debugName
            String debugName = context.irVariable().debugName();
            if (debugName != null && !debugName.isBlank() && !debugName.equals(target) && isCompoundExpression(target)) {
                return RuleResult.noMatch("compound expression '" + target + "' does not propagate onto named local '" + debugName + "'");
            }
            return RuleResult.matched(target, "propagated through copy/cast/phi");
        }

        if (resolved.size() > 1) {
            return RuleResult.ambiguous(resolved, "conflicting source mappings flow into copy/phi");
        }

        return RuleResult.noMatch("RHS variables do not have proven mappings yet");
    }

    private static boolean isCompoundExpression(String target) {
        return target.contains(" ") || target.contains("(") || target.contains("[") || target.contains(".");
    }
}
