package com.mapper.core.matching.rules;

import com.mapper.core.matching.MappingRule;
import com.mapper.core.matching.MatchContext;
import com.mapper.core.matching.RuleResult;
import com.mapper.core.model.IrStmt;
import com.mapper.core.model.StatementKind;
import com.mapper.core.model.VariableKind;

import java.util.List;

// matches IR field reads/writes when a single source field name matches at the same line
public class FieldAccessRule implements MappingRule {

    @Override
    public String name() {
        return "FIELD_ACCESS";
    }

    @Override
    public RuleResult tryMatch(MatchContext context) {
        if (context.line() <= 0) {
            return RuleResult.noMatch("no source line available");
        }

        String irName = context.irVariable().name();
        List<String> fieldHits = context.ir().statementsAt(context.line()).stream()
                .filter(st -> st.kind() == StatementKind.FIELD_READ || st.kind() == StatementKind.FIELD_WRITE)
                .filter(st -> irName.equals(st.targetVar()))
                .map(IrStmt::fieldName)
                .filter(f -> f != null && !f.isBlank())
                .distinct()
                .toList();

        if (fieldHits.isEmpty()) {
            return RuleResult.noMatch("no field access tied to variable at line " + context.line());
        }

        List<String> matchingSourceFields = fieldHits.stream()
                .filter(field -> context.source().variables().stream()
                        .anyMatch(v -> v.kind() == VariableKind.FIELD && v.name().equals(field)))
                .distinct()
                .sorted()
                .toList();

        if (matchingSourceFields.size() == 1) {
            return RuleResult.matched(matchingSourceFields.get(0), "matched field access at line " + context.line());
        }

        if (matchingSourceFields.size() > 1) {
            return RuleResult.ambiguous(matchingSourceFields, "multiple fields accessed at line " + context.line());
        }

        return RuleResult.noMatch("accessed field not declared in method source evidence");
    }
}
