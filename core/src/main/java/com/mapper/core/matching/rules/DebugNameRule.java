package com.mapper.core.matching.rules;

import com.mapper.core.matching.MappingRule;
import com.mapper.core.matching.MatchContext;
import com.mapper.core.matching.RuleResult;
import com.mapper.core.model.SourceVariable;
import com.mapper.core.util.TypeNames;

import java.util.List;

// matches debug variable names from bytecode against variables in scope on the same line
public class DebugNameRule implements MappingRule {

    @Override
    public String name() {
        return "DEBUG_NAME_SCOPE";
    }

    @Override
    public RuleResult tryMatch(MatchContext context) {
        String debugName = context.irVariable().debugName();
        if (debugName == null || debugName.isBlank()) {
            return RuleResult.noMatch("no debug name on IR variable");
        }
        if (debugName.startsWith("this$") || debugName.startsWith("val$")) {
            return RuleResult.noMatch("synthetic inner-class capture debug name");
        }

        List<SourceVariable> candidates = context.source().findByNameInScope(debugName, context.line());
        if (candidates.isEmpty() && context.line() <= 0) {
            // fall back to exact name across method when line info is missing
            candidates = context.source().variables().stream()
                    .filter(v -> v.name().equals(debugName))
                    .toList();
        }

        if (candidates.isEmpty()) {
            return RuleResult.noMatch("debug name '" + debugName + "' not in scope at line " + context.line());
        }

        String irType = context.irVariable().type();
        if (irType != null && !irType.isBlank()) {
            boolean anyKindCompatible = candidates.stream()
                    .anyMatch(src -> isPrimitive(src.type()) == isPrimitive(irType));
            if (!anyKindCompatible) {
                return RuleResult.noMatch("type mismatch between IR '" + irType + "' and debug name '" + debugName + "'");
            }
        }

        if (candidates.size() == 1) {
            return RuleResult.matched(candidates.get(0).name(), "debug name matches source variable in scope");
        }

        List<String> compatible = candidates.stream()
                .filter(src -> TypeNames.sameSimpleType(src.type(), irType))
                .map(SourceVariable::name)
                .distinct()
                .toList();
        if (compatible.size() == 1) {
            return RuleResult.matched(compatible.get(0), "debug name and type match uniquely");
        }

        // all candidates from findByNameInScope share the exact same name (e.g. sibling catch blocks 'e')
        List<String> names = candidates.stream().map(SourceVariable::name).distinct().sorted().toList();
        if (names.size() == 1) {
            return RuleResult.matched(names.get(0), "debug name matches scoped variable '" + names.get(0) + "'");
        }
        return RuleResult.ambiguous(names, "multiple scoped variables share name '" + debugName + "'");
    }

    private static boolean isPrimitive(String type) {
        if (type == null || type.isBlank()) {
            return false;
        }
        return switch (type) {
            case "boolean", "byte", "short", "char", "int", "long", "float", "double" -> true;
            default -> false;
        };
    }
}
