package com.mapper.core.matching;

import com.mapper.core.model.IrMethod;
import com.mapper.core.model.IrVariable;
import com.mapper.core.model.SourceMethod;

import java.util.Map;

// bundles everything a matching rule needs to inspect for one IR variable
public record MatchContext(
        SourceMethod source,
        IrMethod ir,
        IrVariable irVariable,
        int line,
        Map<String, String> knownMappings
) {
}
