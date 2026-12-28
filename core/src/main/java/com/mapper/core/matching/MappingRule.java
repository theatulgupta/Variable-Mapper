package com.mapper.core.matching;

// defines a single rule that tries to match one IR variable to a Java source name
public interface MappingRule {
    String name();

    RuleResult tryMatch(MatchContext context);
}
