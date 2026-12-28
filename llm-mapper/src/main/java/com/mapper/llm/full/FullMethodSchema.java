package com.mapper.llm.full;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;

// strict JSON schema and response DTOs for pure end-to-end LLM variable mapping
public final class FullMethodSchema {

    public static final String SCHEMA_NAME = "full_method_variable_mapping";

    public static final String JSON_SCHEMA = """
            {
              "type": "object",
              "properties": {
                "mappings": {
                  "type": "array",
                  "items": {
                    "type": "object",
                    "properties": {
                      "irVariable": {
                        "type": "string",
                        "description": "Exact IR variable name from the method's IR variable list."
                      },
                      "status": {
                        "type": "string",
                        "enum": ["MAPPED", "SYNTHETIC", "UNMAPPED"],
                        "description": "MAPPED if it corresponds to a Java source variable or expression; SYNTHETIC if compiler helper; UNMAPPED if unknown."
                      },
                      "srcVariable": {
                        "type": "string",
                        "description": "Exact Java source variable name or expression when status is MAPPED, or empty string otherwise."
                      },
                      "line": {
                        "type": "integer",
                        "description": "Java source line number where this variable or expression is defined/evaluated."
                      },
                      "confidence": {
                        "type": "number",
                        "description": "Confidence score between 0.0 and 1.0."
                      }
                    },
                    "required": ["irVariable", "status", "srcVariable", "line", "confidence"],
                    "additionalProperties": false
                  }
                }
              },
              "required": ["mappings"],
              "additionalProperties": false
            }
            """;

    private FullMethodSchema() {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record FullMethodResponse(List<VariableItem> mappings) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record VariableItem(
            String irVariable,
            String status,
            String srcVariable,
            int line,
            double confidence
    ) {
        public String reason() {
            return "llm-full";
        }
    }
}
