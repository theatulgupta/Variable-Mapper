package com.mapper.llm;

import com.mapper.core.matching.VariableMatcher;
import com.mapper.core.model.AnalysisRequest;
import com.mapper.core.model.FrameworkDescriptor;
import com.mapper.core.model.IrExpr;
import com.mapper.core.model.IrIndex;
import com.mapper.core.model.IrMethod;
import com.mapper.core.model.IrStmt;
import com.mapper.core.model.IrVariable;
import com.mapper.core.model.LineSpan;
import com.mapper.core.model.LlmCapabilities;
import com.mapper.core.model.LlmRequest;
import com.mapper.core.model.LlmResponse;
import com.mapper.core.model.MappingMode;
import com.mapper.core.model.MappingReport;
import com.mapper.core.model.MethodKey;
import com.mapper.core.model.SourceExpr;
import com.mapper.core.model.SourceIndex;
import com.mapper.core.model.SourceMethod;
import com.mapper.core.model.SourceStmt;
import com.mapper.core.model.SourceVariable;
import com.mapper.core.model.StatementKind;
import com.mapper.core.model.VariableKind;
import com.mapper.core.pipeline.ProgressListener;
import com.mapper.core.spi.FrameworkAnalyzer;
import com.mapper.core.spi.LlmClient;
import com.mapper.llm.shared.EnvConfig;
import com.mapper.llm.shared.LlmModeEngineImpl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

// unit tests for hybrid cascade unlocks, retry loops, and sanity-check rejections
class LlmModeEngineTest {

    @Test
    void hybridModeResolvesAmbiguousTieAndUnlocksDownstreamDeterministicCascade(@TempDir Path tempDir) {
        MethodKey key = MethodKey.of("com.example.App", "int", "compute", List.of("int"));

        SourceMethod source = new SourceMethod(
                key, 10, 20, "com/example/App.java",
                List.of(
                        new SourceVariable("this", "com.example.App", VariableKind.THIS, -1, new LineSpan(10, 20)),
                        new SourceVariable("x", "int", VariableKind.PARAM, 0, new LineSpan(10, 20)),
                        new SourceVariable("alpha", "int", VariableKind.LOCAL, -1, new LineSpan(12, 20)),
                        new SourceVariable("beta", "int", VariableKind.LOCAL, -1, new LineSpan(12, 20)),
                        new SourceVariable("total", "int", VariableKind.LOCAL, -1, new LineSpan(13, 20))
                ),
                List.of(
                        new SourceStmt(12, StatementKind.ASSIGN, "alpha"),
                        new SourceStmt(12, StatementKind.ASSIGN, "beta"),
                        new SourceStmt(13, StatementKind.RETURN, null)
                ),
                List.of(
                        new SourceExpr(new LineSpan(13, 13), "+:alpha,1", "alpha + 1")
                )
        );

        IrMethod ir = new IrMethod(
                key, 0,
                List.of(
                        new IrVariable("v1", "com.example.App", VariableKind.THIS, -1, null, 10),
                        new IrVariable("v2", "int", VariableKind.PARAM, 0, null, 10),
                        new IrVariable("v3", "int", VariableKind.TEMP, -1, null, 12),
                        new IrVariable("v4", "int", VariableKind.TEMP, -1, null, 13)
                ),
                List.of(
                        new IrStmt(12, StatementKind.ASSIGN, "v3", List.of("v2"), null),
                        new IrStmt(13, StatementKind.ASSIGN, "v4", List.of("v3"), null, new IrExpr("+", List.of("v3", "#1")))
                ),
                "v3 = assign(v2);\nv4 = v3 + 1;"
        );

        LlmClient fakeClient = fakeClient(req -> """
                {
                  "resolutions": [
                    {
                      "irVariable": "v3",
                      "resolutionKind": "CANDIDATE",
                      "target": "alpha",
                      "confidence": 0.95,
                      "reason": "v3 feeds alpha + 1 on line 13"
                    },
                    {
                      "irVariable": "v4",
                      "resolutionKind": "CANDIDATE",
                      "target": "hallucinatedVar",
                      "confidence": 0.99,
                      "reason": "should be rejected because v4 is not in target ambiguous set"
                    }
                  ]
                }
                """);

        EnvConfig cfg = new EnvConfig(Map.of("LLM_CONCURRENCY", "1", "LLM_MIN_CONFIDENCE", "0.70", "LLM_FEEDBACK_RETRIES", "0"));
        LlmModeEngineImpl engine = new LlmModeEngineImpl(cfg, fakeClient);
        AnalysisRequest req = new AnalysisRequest(tempDir, tempDir, tempDir, List.of(), "com.example.App", tempDir, "cha", false, true);

        MappingReport report = engine.runMode(
                MappingMode.HYBRID, false, req, dummyFramework(),
                new SourceIndex(Map.of(key, source), List.of()),
                new IrIndex(Map.of(key, ir), List.of()),
                new VariableMatcher(),
                ProgressListener.NOOP
        );

        assertEquals(4, report.mappedVariableCount());
        assertEquals(0, report.ambiguousVariableCount());
        assertEquals(0, report.unmappedVariableCount());
        assertEquals(1, report.llmStats().suggestionsAccepted());
        assertEquals(1, report.llmStats().suggestionsRejected());
        assertEquals(1, report.llmStats().cascadeUnlockedByDet());
        assertTrue(report.mappedByMethod().get(key).stream()
                .anyMatch(e -> e.irVariable().equals("v4") && e.srcVariable().equals("alpha + 1")));
    }

    @Test
    void hybridModeRetriesWhenVariableIsOmittedOrDuplicateCandidateClaimedOnSameLine(@TempDir Path tempDir) {
        MethodKey key = MethodKey.of("com.example.App", "int", "pair", List.of("int"));

        SourceMethod source = new SourceMethod(
                key, 10, 20, "com/example/App.java",
                List.of(
                        new SourceVariable("this", "com.example.App", VariableKind.THIS, -1, new LineSpan(10, 20)),
                        new SourceVariable("x", "int", VariableKind.PARAM, 0, new LineSpan(10, 20)),
                        new SourceVariable("a", "int", VariableKind.LOCAL, -1, new LineSpan(12, 20)),
                        new SourceVariable("b", "int", VariableKind.LOCAL, -1, new LineSpan(12, 20))
                ),
                List.of(
                        new SourceStmt(12, StatementKind.ASSIGN, "a"),
                        new SourceStmt(12, StatementKind.ASSIGN, "b")
                ),
                List.of()
        );

        // 3 IR assignments on line 12 so StatementOrderRule leaves v3, v4, v5 AMBIGUOUS between [a, b]
        IrMethod ir = new IrMethod(
                key, 0,
                List.of(
                        new IrVariable("v1", "com.example.App", VariableKind.THIS, -1, null, 10),
                        new IrVariable("v2", "int", VariableKind.PARAM, 0, null, 10),
                        new IrVariable("v3", "int", VariableKind.TEMP, -1, null, 12),
                        new IrVariable("v4", "int", VariableKind.TEMP, -1, null, 12),
                        new IrVariable("v5", "int", VariableKind.TEMP, -1, null, 12)
                ),
                List.of(
                        new IrStmt(12, StatementKind.ASSIGN, "v3", List.of("v2"), null),
                        new IrStmt(12, StatementKind.ASSIGN, "v4", List.of("v2"), null),
                        new IrStmt(12, StatementKind.ASSIGN, "v5", List.of("v2"), null)
                ),
                "raw"
        );

        AtomicInteger calls = new AtomicInteger(0);
        LlmClient fakeClient = fakeClient(req -> {
            int c = calls.incrementAndGet();
            if (c == 1) {
                // Attempt 1: claims 'a' for BOTH v3 and v4, and omits v5 entirely
                return """
                        {
                          "resolutions": [
                            { "irVariable": "v3", "resolutionKind": "CANDIDATE", "target": "a", "confidence": 0.95, "reason": "first" },
                            { "irVariable": "v4", "resolutionKind": "CANDIDATE", "target": "a", "confidence": 0.90, "reason": "dup claim" }
                          ]
                        }
                        """;
            }
            // Attempt 2: fixes v4 -> 'b' and v5 -> 'a + b'
            return """
                    {
                      "resolutions": [
                        { "irVariable": "v4", "resolutionKind": "CANDIDATE", "target": "b", "confidence": 0.95, "reason": "second" },
                        { "irVariable": "v5", "resolutionKind": "EXPRESSION", "target": "a + b", "confidence": 0.92, "reason": "sum expr" }
                      ]
                    }
                    """;
        });

        EnvConfig cfg = new EnvConfig(Map.of("LLM_CONCURRENCY", "1", "LLM_MIN_CONFIDENCE", "0.70", "LLM_FEEDBACK_RETRIES", "2"));
        LlmModeEngineImpl engine = new LlmModeEngineImpl(cfg, fakeClient);
        AnalysisRequest req = new AnalysisRequest(tempDir, tempDir, tempDir, List.of(), "com.example.App", tempDir, "cha", false, true);

        MappingReport report = engine.runMode(
                MappingMode.HYBRID, false, req, dummyFramework(),
                new SourceIndex(Map.of(key, source), List.of()),
                new IrIndex(Map.of(key, ir), List.of()),
                new VariableMatcher(),
                ProgressListener.NOOP
        );

        assertEquals(2, calls.get());
        assertEquals(5, report.mappedVariableCount());
        assertEquals(0, report.ambiguousVariableCount());
    }

    @Test
    void fullLlmModeAcceptsGroundedMappingsAndRejectsBareLiteralsAndLeakedIrTemps(@TempDir Path tempDir) {
        MethodKey key = MethodKey.of("com.example.App", "int", "inc", List.of("int"));

        SourceMethod source = new SourceMethod(
                key, 5, 9, "com/example/App.java",
                List.of(
                        new SourceVariable("this", "com.example.App", VariableKind.THIS, -1, new LineSpan(5, 9)),
                        new SourceVariable("seed", "int", VariableKind.PARAM, 0, new LineSpan(5, 9))
                ),
                List.of(new SourceStmt(6, StatementKind.RETURN, null)),
                List.of(new SourceExpr(new LineSpan(6, 6), "+:seed,1", "seed + 1"))
        );

        IrMethod ir = new IrMethod(
                key, 0,
                List.of(
                        new IrVariable("r0", "com.example.App", VariableKind.THIS, -1, null, 5),
                        new IrVariable("i0", "int", VariableKind.PARAM, 0, null, 5),
                        new IrVariable("$i1", "int", VariableKind.TEMP, -1, null, 6),
                        new IrVariable("$Fake", "int", VariableKind.TEMP, -1, null, 6),
                        new IrVariable("$Lit", "int", VariableKind.TEMP, -1, null, 6)
                ),
                List.of(),
                "raw"
        );

        LlmClient fakeClient = fakeClient(req -> """
                {
                  "mappings": [
                    { "irVariable": "r0", "status": "MAPPED", "srcVariable": "this", "line": 5, "confidence": 0.99, "reason": "receiver" },
                    { "irVariable": "i0", "status": "MAPPED", "srcVariable": "seed", "line": 5, "confidence": 0.99, "reason": "param 0" },
                    { "irVariable": "$i1", "status": "MAPPED", "srcVariable": "seed + 1", "line": 6, "confidence": 0.95, "reason": "addition" },
                    { "irVariable": "$Fake", "status": "MAPPED", "srcVariable": "$i1 + 1", "line": 6, "confidence": 0.95, "reason": "leaked IR temp" },
                    { "irVariable": "$Lit", "status": "MAPPED", "srcVariable": "42", "line": 6, "confidence": 0.95, "reason": "bare literal" }
                  ]
                }
                """);

        EnvConfig cfg = new EnvConfig(Map.of("LLM_CONCURRENCY", "1", "LLM_MIN_CONFIDENCE", "0.70", "LLM_FEEDBACK_RETRIES", "0"));
        LlmModeEngineImpl engine = new LlmModeEngineImpl(cfg, fakeClient);
        AnalysisRequest req = new AnalysisRequest(tempDir, tempDir, tempDir, List.of(), "com.example.App", tempDir, "cha", false, true);

        MappingReport report = engine.runMode(
                MappingMode.LLM, false, req, dummyFramework(),
                new SourceIndex(Map.of(key, source), List.of()),
                new IrIndex(Map.of(key, ir), List.of()),
                new VariableMatcher(),
                ProgressListener.NOOP
        );

        assertEquals(3, report.mappedVariableCount());
        assertEquals(2, report.llmStats().suggestionsRejected());
    }

    private static LlmClient fakeClient(Function<LlmRequest, String> responder) {
        return new LlmClient() {
            @Override
            public String providerId() {
                return "fake-llm";
            }

            @Override
            public String modelId() {
                return "fake-model";
            }

            @Override
            public LlmCapabilities capabilities() {
                return new LlmCapabilities(true, true, false, 128_000);
            }

            @Override
            public void validateConfiguration() {
            }

            @Override
            public LlmResponse completeJson(LlmRequest request) {
                return new LlmResponse(responder.apply(request), 120, 45, 5L, false, "fake-model");
            }
        };
    }

    private static FrameworkAnalyzer dummyFramework() {
        return new FrameworkAnalyzer() {
            @Override
            public FrameworkDescriptor descriptor() {
                return new FrameworkDescriptor("soot", "jimple-variable", ".jimple");
            }

            @Override
            public IrIndex analyze(AnalysisRequest request) {
                return new IrIndex(Map.of(), List.of());
            }
        };
    }
}
