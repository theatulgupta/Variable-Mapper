package com.mapper.llm.hybrid;

import java.util.List;

// strict JSON schema and response DTOs for hybrid disambiguation (candidate pick OR grounded source expression)
public final class HybridSchema {

    public static final String SCHEMA_NAME = "hybrid_variable_disambiguation";

    public static final String JSON_SCHEMA = """
            {
              "type": "object",
              "properties": {
                "resolutions": {
                  "type": "array",
                  "items": {
                    "type": "object",
                    "properties": {
                      "irVariable": {
                        "type": "string",
                        "description": "Exact IR variable name from the unresolved target list."
                      },
                      "resolutionKind": {
                        "type": "string",
                        "enum": ["CANDIDATE", "EXPRESSION", "UNRESOLVED"],
                        "description": "CANDIDATE if it directly holds one of Allowed Candidates; EXPRESSION if it holds an exact Java source sub-expression from the method; UNRESOLVED only if neither can be justified."
                      },
                      "target": {
                        "type": "string",
                        "description": "Exact candidate name (for CANDIDATE), exact Java source expression (for EXPRESSION), or UNRESOLVED."
                      },
                      "confidence": {
                        "type": "number",
                        "description": "Confidence score between 0.0 and 1.0."
                      },
                      "reason": {
                        "type": "string",
                        "description": "Max 6 words citing the defining IR op."
                      }
                    },
                    "required": ["irVariable", "resolutionKind", "target", "confidence", "reason"],
                    "additionalProperties": false
                  }
                }
              },
              "required": ["resolutions"],
              "additionalProperties": false
            }
            """;

    private HybridSchema() {
    }

    public record HybridBatchResponse(List<ResolutionItem> resolutions) {
    }

    public record ResolutionItem(
            String irVariable,
            String resolutionKind,
            String target,
            double confidence,
            String reason
    ) {
    }
}
