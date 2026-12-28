package com.mapper.core.matching.rules;

import com.mapper.core.matching.MappingRule;
import com.mapper.core.matching.MatchContext;
import com.mapper.core.matching.RuleResult;
import com.mapper.core.model.IrVariable;
import com.mapper.core.model.SourceVariable;
import com.mapper.core.model.VariableKind;

import java.util.Optional;

// maps receiver and positional parameters directly from method signature
public class ParamAndThisRule implements MappingRule {

    @Override
    public String name() {
        return "PARAM_AND_THIS";
    }

    @Override
    public RuleResult tryMatch(MatchContext context) {
        IrVariable irVar = context.irVariable();
        if (irVar.kind() == VariableKind.THIS) {
            return context.source().findThis()
                    .map(src -> RuleResult.matched(src.name(), "receiver matches source this"))
                    .orElseGet(() -> RuleResult.noMatch("method has no source this receiver"));
        }

        if (irVar.kind() == VariableKind.PARAM && irVar.paramIndex() >= 0) {
            Optional<SourceVariable> param = context.source().findParam(irVar.paramIndex());
            if (param.isPresent()) {
                String srcName = param.get().name();
                if (srcName.startsWith("this$") || srcName.startsWith("val$")) {
                    return RuleResult.noMatch("synthetic outer/capture parameter at index " + irVar.paramIndex());
                }
                return RuleResult.matched(srcName, "parameter index " + irVar.paramIndex());
            }
            return RuleResult.noMatch("no source parameter at index " + irVar.paramIndex());
        }

        return RuleResult.noMatch("not a receiver or parameter");
    }
}
