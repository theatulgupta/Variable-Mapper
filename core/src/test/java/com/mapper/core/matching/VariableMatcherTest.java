package com.mapper.core.matching;

import com.mapper.core.model.IrExpr;
import com.mapper.core.model.IrIndex;
import com.mapper.core.model.IrMethod;
import com.mapper.core.model.IrStmt;
import com.mapper.core.model.IrVariable;
import com.mapper.core.model.LineSpan;
import com.mapper.core.model.MappingReport;
import com.mapper.core.model.MethodKey;
import com.mapper.core.model.SourceExpr;
import com.mapper.core.model.SourceIndex;
import com.mapper.core.model.SourceMethod;
import com.mapper.core.model.SourceStmt;
import com.mapper.core.model.SourceVariable;
import com.mapper.core.model.StatementKind;
import com.mapper.core.model.VariableKind;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

// unit tests for the deterministic matching rules, ambiguity checks, and synthetic filtering
class VariableMatcherTest {

    @Test
    void mapsParamsAndPropagatesCopyDeterministically() {
        MethodKey key = MethodKey.of("com.example.App", "int", "add", List.of("int", "int"));

        SourceMethod source = new SourceMethod(
                key, 5,
                List.of(
                        new SourceVariable("a", "int", VariableKind.PARAM, 0, new LineSpan(5, 8)),
                        new SourceVariable("b", "int", VariableKind.PARAM, 1, new LineSpan(5, 8)),
                        new SourceVariable("sum", "int", VariableKind.LOCAL, -1, new LineSpan(6, 8))
                ),
                List.of(
                        new SourceStmt(6, StatementKind.ASSIGN, "sum")
                )
        );

        IrMethod ir = new IrMethod(
                key, 1,
                List.of(
                        new IrVariable("i0", "int", VariableKind.PARAM, 0, null, 5),
                        new IrVariable("i1", "int", VariableKind.PARAM, 1, null, 5),
                        new IrVariable("i2", "int", VariableKind.LOCAL, -1, null, 6),
                        new IrVariable("i3", "int", VariableKind.TEMP, -1, null, 7),
                        new IrVariable("i4", "int", VariableKind.TEMP, -1, null, 8)
                ),
                List.of(
                        new IrStmt(6, StatementKind.ASSIGN, "i2", List.of("i0", "i1"), null),
                        new IrStmt(7, StatementKind.COPY, "i3", List.of("i2"), null)
                ),
                "raw ir"
        );

        MappingReport report = new VariableMatcher().match(
                new SourceIndex(Map.of(key, source), List.of()),
                new IrIndex(Map.of(key, ir), List.of())
        );

        assertEquals(4, report.mappedVariableCount());
        assertEquals(1, report.syntheticVariableCount());
        assertEquals(0, report.unmappedVariableCount());
        assertTrue(report.mappedByMethod().get(key).stream()
                .anyMatch(e -> e.irVariable().equals("i3") && e.srcVariable().equals("sum")));
        assertEquals("i4", report.syntheticVariables().get(0).irVariable());
    }

    @Test
    void disambiguatesMultipleDeclarationsOnSameLineByOrder() {
        MethodKey key = MethodKey.of("com.example.App", "void", "main", List.of("java.lang.String[]"));

        SourceMethod source = new SourceMethod(
                key, 5,
                List.of(
                        new SourceVariable("args", "java.lang.String[]", VariableKind.PARAM, 0, new LineSpan(5, 10)),
                        new SourceVariable("a", "int", VariableKind.LOCAL, -1, new LineSpan(6, 10)),
                        new SourceVariable("b", "int", VariableKind.LOCAL, -1, new LineSpan(6, 10))
                ),
                List.of(
                        new SourceStmt(6, StatementKind.ASSIGN, "a"),
                        new SourceStmt(6, StatementKind.ASSIGN, "b")
                )
        );

        IrMethod ir = new IrMethod(
                key, 0,
                List.of(
                        new IrVariable("r0", "java.lang.String[]", VariableKind.PARAM, 0, null, 5),
                        new IrVariable("t0", "int", VariableKind.LOCAL, -1, null, 6),
                        new IrVariable("t1", "int", VariableKind.LOCAL, -1, null, 6)
                ),
                List.of(
                        new IrStmt(6, StatementKind.ASSIGN, "t0", List.of("r0"), null),
                        new IrStmt(6, StatementKind.ASSIGN, "t1", List.of("t0"), null)
                ),
                "raw ir"
        );

        MappingReport report = new VariableMatcher().match(
                new SourceIndex(Map.of(key, source), List.of()),
                new IrIndex(Map.of(key, ir), List.of())
        );

        assertEquals(3, report.mappedVariableCount());
        assertEquals(0, report.ambiguousVariableCount());
        assertTrue(report.mappedByMethod().get(key).stream()
                .anyMatch(e -> e.irVariable().equals("t0") && e.srcVariable().equals("a")));
        assertTrue(report.mappedByMethod().get(key).stream()
                .anyMatch(e -> e.irVariable().equals("t1") && e.srcVariable().equals("b")));
    }

    @Test
    void doesNotMapIntermediateCallArgTempToReceiver() {
        MethodKey key = MethodKey.of("com.example.App", "void", "build", List.of());

        SourceMethod source = new SourceMethod(
                key, 10,
                List.of(
                        new SourceVariable("n", "com.example.Node", VariableKind.LOCAL, -1, new LineSpan(11, 12))
                ),
                List.of(
                        new SourceStmt(11, StatementKind.CALL, "n")
                )
        );

        IrMethod ir = new IrMethod(
                key, 0,
                List.of(
                        new IrVariable("$stack5", "com.example.Node", VariableKind.TEMP, -1, null, 11),
                        new IrVariable("$stack6", "com.example.Node", VariableKind.TEMP, -1, null, 11)
                ),
                List.of(
                        new IrStmt(11, StatementKind.ASSIGN, "$stack5", List.of(), null),
                        new IrStmt(11, StatementKind.CALL, "$stack6", List.of("$stack5"), null)
                ),
                "raw ir"
        );

        MappingReport report = new VariableMatcher().match(
                new SourceIndex(Map.of(key, source), List.of()),
                new IrIndex(Map.of(key, ir), List.of())
        );

        assertEquals(1, report.mappedVariableCount());
        assertEquals("$stack6", report.mappedByMethod().get(key).get(0).irVariable());
        assertEquals("n", report.mappedByMethod().get(key).get(0).srcVariable());
    }

    @Test
    void resolvesUniqueSimpleLeafTypeFallback() {
        MethodKey sourceKey = MethodKey.of("org.h2.constraint.ConstraintCheck", "org.h2.value.Type", "getConstraintType", List.of());
        MethodKey irKey = MethodKey.of("org.h2.constraint.ConstraintCheck", "org.h2.constraint.Constraint$Type", "getConstraintType", List.of());

        SourceMethod ev = new SourceMethod(sourceKey, 10, List.of(), List.of());
        SourceIndex map = new SourceIndex(Map.of(sourceKey, ev), List.of());
        assertTrue(map.find(irKey).isPresent());
        assertEquals(sourceKey, map.find(irKey).get().methodKey());
    }

    @Test
    void rejectsPrimitiveSourceMatchedAgainstReferenceIrVar() {
        MethodKey key = MethodKey.of("com.example.App", "int", "work", List.of());

        SourceMethod source = new SourceMethod(
                key, 10,
                List.of(
                        new SourceVariable("bytesRead", "int", VariableKind.LOCAL, -1, new LineSpan(11, 15))
                ),
                List.of(
                        new SourceStmt(13, StatementKind.ASSIGN, "bytesRead")
                )
        );

        IrMethod ir = new IrMethod(
                key, 0,
                List.of(
                        new IrVariable("ex", "java.lang.ArithmeticException", VariableKind.LOCAL, -1, "ex", 13)
                ),
                List.of(
                        new IrStmt(13, StatementKind.ASSIGN, "ex", List.of(), null)
                ),
                "raw ir"
        );

        MappingReport report = new VariableMatcher().match(
                new SourceIndex(Map.of(key, source), List.of()),
                new IrIndex(Map.of(key, ir), List.of())
        );

        assertEquals(0, report.mappedVariableCount());
        assertEquals(1, report.unmappedVariableCount());
    }

    @Test
    void mapsArrayInitializerReceiverAndExpressionsDeterministically() {
        MethodKey key = MethodKey.of("com.example.App", "int", "loopsAndArrays", List.of("int"));

        SourceMethod source = new SourceMethod(
                key, 125,
                List.of(
                        new SourceVariable("this", "com.example.App", VariableKind.THIS, -1, new LineSpan(125, 131)),
                        new SourceVariable("seed", "int", VariableKind.PARAM, 0, new LineSpan(125, 131)),
                        new SourceVariable("lineArr", "int[]", VariableKind.LOCAL, -1, new LineSpan(126, 131))
                ),
                List.of(
                        new SourceStmt(126, StatementKind.ASSIGN, "lineArr")
                ),
                List.of(
                        new SourceExpr(new LineSpan(126, 126), "+:seed,1", "seed + 1"),
                        new SourceExpr(new LineSpan(126, 126), "+:seed,2", "seed + 2")
                )
        );

        IrMethod ir = new IrMethod(
                key, 1,
                List.of(
                        new IrVariable("v1", "com.example.App", VariableKind.THIS, -1, null, 125),
                        new IrVariable("v2", "int", VariableKind.PARAM, 0, null, 125),
                        new IrVariable("v5", "", VariableKind.TEMP, -1, null, 126),
                        new IrVariable("v8", "", VariableKind.TEMP, -1, null, 126),
                        new IrVariable("v10", "", VariableKind.TEMP, -1, null, 126)
                ),
                List.of(
                        new IrStmt(126, StatementKind.ASSIGN, "v5", List.of(), null,
                                new IrExpr("newarray", List.of())),
                        new IrStmt(126, StatementKind.ASSIGN, null, List.of("v5", "v2"), null,
                                new IrExpr("astore", List.of("v5", "#0", "v2"))),
                        new IrStmt(126, StatementKind.ASSIGN, "v8", List.of("v2"), null,
                                new IrExpr("+", List.of("v2", "#1"))),
                        new IrStmt(126, StatementKind.ASSIGN, null, List.of("v5", "v8"), null,
                                new IrExpr("astore", List.of("v5", "#1", "v8"))),
                        new IrStmt(126, StatementKind.ASSIGN, "v10", List.of("v2"), null,
                                new IrExpr("+", List.of("v2", "#2"))),
                        new IrStmt(126, StatementKind.ASSIGN, null, List.of("v5", "v10"), null,
                                new IrExpr("astore", List.of("v5", "#2", "v10")))
                ),
                "raw ir"
        );

        MappingReport report = new VariableMatcher().match(
                new SourceIndex(Map.of(key, source), List.of()),
                new IrIndex(Map.of(key, ir), List.of())
        );

        assertEquals(5, report.mappedVariableCount());
        assertTrue(report.mappedByMethod().get(key).stream().anyMatch(e -> e.irVariable().equals("v5") && e.srcVariable().equals("lineArr")));
        assertTrue(report.mappedByMethod().get(key).stream().anyMatch(e -> e.irVariable().equals("v8") && e.srcVariable().equals("seed + 1")));
        assertTrue(report.mappedByMethod().get(key).stream().anyMatch(e -> e.irVariable().equals("v10") && e.srcVariable().equals("seed + 2")));
    }

    @Test
    void skipsIntermediateBoxedArgsAndFluentBuilderReceivers() {
        MethodKey key = MethodKey.of("com.example.App", "int", "chain", List.of());

        SourceMethod source = new SourceMethod(
                key, 10,
                List.of(
                        new SourceVariable("nums", "java.util.List", VariableKind.LOCAL, -1, new LineSpan(11, 20)),
                        new SourceVariable("built", "int", VariableKind.LOCAL, -1, new LineSpan(14, 20))
                ),
                List.of(
                        new SourceStmt(11, StatementKind.CALL, "nums"),
                        new SourceStmt(new LineSpan(14, 16), StatementKind.CALL, "built")
                )
        );

        IrMethod ir = new IrMethod(
                key, 0,
                List.of(
                        new IrVariable("$b1", "java.lang.Integer", VariableKind.TEMP, -1, null, 11),
                        new IrVariable("$list", "java.util.List", VariableKind.TEMP, -1, null, 11),
                        new IrVariable("v1", "", VariableKind.TEMP, -1, null, 14),
                        new IrVariable("v2", "", VariableKind.TEMP, -1, null, 15),
                        new IrVariable("v3", "", VariableKind.TEMP, -1, null, 16)
                ),
                List.of(
                        new IrStmt(11, StatementKind.CALL, "$b1", List.of(), null),
                        new IrStmt(11, StatementKind.CALL, "$list", List.of("$b1"), null),
                        new IrStmt(14, StatementKind.ASSIGN, "v1", List.of(), null),
                        new IrStmt(15, StatementKind.CALL, "v2", List.of("v1"), null),
                        new IrStmt(16, StatementKind.CALL, "v3", List.of("v2"), null)
                ),
                "raw ir"
        );

        MappingReport report = new VariableMatcher().match(
                new SourceIndex(Map.of(key, source), List.of()),
                new IrIndex(Map.of(key, ir), List.of())
        );

        assertEquals(2, report.mappedVariableCount());
        assertTrue(report.mappedByMethod().get(key).stream().anyMatch(e -> e.irVariable().equals("$list") && e.srcVariable().equals("nums")));
        assertTrue(report.mappedByMethod().get(key).stream().anyMatch(e -> e.irVariable().equals("v3") && e.srcVariable().equals("built")));
    }

    @Test
    void doesNotMapTempFeedingFieldReadToOuterTarget() {
        MethodKey key = MethodKey.of("com.example.App", "void", "init", List.of());

        SourceMethod source = new SourceMethod(
                key, 30,
                List.of(
                        new SourceVariable("this", "com.example.App", VariableKind.THIS, -1, new LineSpan(30, 35)),
                        new SourceVariable("dropAction", "java.lang.Object", VariableKind.FIELD, -1, new LineSpan(30, 35))
                ),
                List.of(
                        new SourceStmt(new LineSpan(32, 33), StatementKind.FIELD_WRITE, "dropAction")
                ),
                List.of(
                        new SourceExpr(new LineSpan(32, 32), IrExpr.canonicalKey("call", List.of("this", "getDatabase")), "getDatabase()"),
                        new SourceExpr(new LineSpan(32, 32), IrExpr.canonicalKey("call", List.of("getDatabase()", "getSettings")), "getDatabase().getSettings()"),
                        new SourceExpr(new LineSpan(32, 32), IrExpr.canonicalKey("fget", List.of("getDatabase().getSettings()", "dropRestrict")), "getDatabase().getSettings().dropRestrict")
                )
        );

        IrMethod ir = new IrMethod(
                key, 0,
                List.of(
                        new IrVariable("v1", "com.example.App", VariableKind.THIS, -1, null, 30),
                        new IrVariable("v8", "", VariableKind.TEMP, -1, null, 32),
                        new IrVariable("v10", "", VariableKind.TEMP, -1, null, 32),
                        new IrVariable("v11", "", VariableKind.TEMP, -1, null, 32)
                ),
                List.of(
                        new IrStmt(32, StatementKind.CALL, "v8", List.of("v1"), null,
                                new IrExpr("call", List.of("v1", "#getDatabase"))),
                        new IrStmt(32, StatementKind.CALL, "v10", List.of("v8"), null,
                                new IrExpr("call", List.of("v8", "#getSettings"))),
                        new IrStmt(32, StatementKind.FIELD_READ, "v11", List.of("v10"), "dropRestrict",
                                new IrExpr("fget", List.of("v10", "#dropRestrict")))
                ),
                "raw ir"
        );

        MappingReport report = new VariableMatcher().match(
                new SourceIndex(Map.of(key, source), List.of()),
                new IrIndex(Map.of(key, ir), List.of())
        );

        assertTrue(report.mappedByMethod().get(key).stream().anyMatch(e -> e.irVariable().equals("v8") && e.srcVariable().equals("getDatabase()")));
        assertTrue(report.mappedByMethod().get(key).stream().anyMatch(e -> e.irVariable().equals("v10") && e.srcVariable().equals("getDatabase().getSettings()")));
        assertTrue(report.mappedByMethod().get(key).stream().anyMatch(e -> e.irVariable().equals("v11") && e.srcVariable().equals("getDatabase().getSettings().dropRestrict")));
    }

    @Test
    void doesNotMapTaiePercentTempFeedingFieldReadToOuterTarget() {
        MethodKey key = MethodKey.of("com.example.Parser", "void", "parseCreate", List.of());

        SourceMethod seededSource = new SourceMethod(
                key, 6700,
                List.of(
                        new SourceVariable("this", "com.example.Parser", VariableKind.THIS, -1, new LineSpan(6700, 6715)),
                        new SourceVariable("nullsDistinct", "java.lang.Object", VariableKind.LOCAL, -1, new LineSpan(6700, 6715))
                ),
                List.of(
                        new SourceStmt(6709, StatementKind.CALL, "nullsDistinct")
                ),
                List.of(
                        new SourceExpr(new LineSpan(6709, 6709), IrExpr.canonicalKey("fget", List.of("this", "database")), "database"),
                        new SourceExpr(new LineSpan(6709, 6709), IrExpr.canonicalKey("call", List.of("database", "getMode")), "database.getMode()"),
                        new SourceExpr(new LineSpan(6709, 6709), IrExpr.canonicalKey("fget", List.of("database.getMode()", "nullsDistinct")), "database.getMode().nullsDistinct")
                )
        );

        IrMethod seededIr = new IrMethod(
                key, 0,
                List.of(
                        new IrVariable("%v111", "com.example.Database", VariableKind.TEMP, -1, null, 6709),
                        new IrVariable("%v112", "com.example.Mode", VariableKind.TEMP, -1, null, 6709),
                        new IrVariable("%v113", "java.lang.Object", VariableKind.TEMP, -1, null, 6709)
                ),
                List.of(
                        new IrStmt(6709, StatementKind.FIELD_READ, "%v111", List.of(), "database",
                                new IrExpr("fget", List.of("#this", "#database"))),
                        new IrStmt(6709, StatementKind.CALL, "%v112", List.of("%v111"), null,
                                new IrExpr("call", List.of("%v111", "#getMode"))),
                        new IrStmt(6709, StatementKind.FIELD_READ, "%v113", List.of("%v112"), "nullsDistinct",
                                new IrExpr("fget", List.of("%v112", "#nullsDistinct")))
                ),
                "raw ir"
        );

        MappingReport report = new VariableMatcher().match(
                new SourceIndex(Map.of(key, seededSource), List.of()),
                new IrIndex(Map.of(key, seededIr), List.of())
        );

        assertTrue(report.mappedByMethod().get(key).stream().noneMatch(e -> e.irVariable().equals("%v112") && e.srcVariable().equals("nullsDistinct")));
        assertTrue(report.mappedByMethod().get(key).stream().anyMatch(e -> e.irVariable().equals("%v112") && e.srcVariable().equals("database.getMode()")));
        assertTrue(report.mappedByMethod().get(key).stream().anyMatch(e -> e.irVariable().equals("%v113") && e.srcVariable().equals("database.getMode().nullsDistinct")));
    }

    @Test
    void fieldAccessFallbackWaitsForParamsSoQualifiedExprMatchesRegardlessOfVarOrder() {
        MethodKey key = MethodKey.of("com.example.AVRDisassembler", "int", "readop_0", List.of("com.example.AVRDisassembler"));

        SourceMethod source = new SourceMethod(
                key, 313,
                List.of(
                        new SourceVariable("d", "com.example.AVRDisassembler", VariableKind.PARAM, 0, new LineSpan(313, 316)),
                        new SourceVariable("word0", "int", VariableKind.FIELD, -1, new LineSpan(313, 316)),
                        new SourceVariable("result", "int", VariableKind.LOCAL, -1, new LineSpan(314, 316))
                ),
                List.of(
                        new SourceStmt(314, StatementKind.ASSIGN, "result")
                ),
                List.of(
                        new SourceExpr(new LineSpan(314, 314), IrExpr.canonicalKey("fget", List.of("d", "word0")), "d.word0"),
                        new SourceExpr(new LineSpan(314, 314), IrExpr.canonicalKey(">>>", List.of("d.word0", "4")), "d.word0 >>> 4")
                )
        );

        IrMethod ir = new IrMethod(
                key, 0,
                List.of(
                        new IrVariable("d", "com.example.AVRDisassembler", VariableKind.PARAM, 0, "d", 314),
                        new IrVariable("%v3", "int", VariableKind.TEMP, -1, null, 314),
                        new IrVariable("%v5", "int", VariableKind.TEMP, -1, null, 314),
                        new IrVariable("result", "int", VariableKind.LOCAL, -1, "result", 314)
                ),
                List.of(
                        new IrStmt(314, StatementKind.FIELD_READ, "%v3", List.of("d"), "word0",
                                new IrExpr("fget", List.of("d", "#word0"))),
                        new IrStmt(314, StatementKind.ASSIGN, "%v5", List.of("%v3"), null,
                                new IrExpr(">>>", List.of("%v3", "#4"))),
                        new IrStmt(314, StatementKind.ASSIGN, "result", List.of("%v5"), null,
                                new IrExpr("&", List.of("%v5", "#31")))
                ),
                "raw ir"
        );

        MappingReport report = new VariableMatcher().match(
                new SourceIndex(Map.of(key, source), List.of()),
                new IrIndex(Map.of(key, ir), List.of())
        );

        assertTrue(report.mappedByMethod().get(key).stream().anyMatch(e -> e.irVariable().equals("%v3") && e.srcVariable().equals("d.word0")));
        assertTrue(report.mappedByMethod().get(key).stream().anyMatch(e -> e.irVariable().equals("%v5") && e.srcVariable().equals("d.word0 >>> 4")));
    }

    @Test
    void matchesBooleanLiteralCallArgsNormalizedToOneAndZero() {
        MethodKey key = MethodKey.of("com.example.App", "int", "run", List.of("int"));

        SourceMethod source = new SourceMethod(
                key, 10,
                List.of(
                        new SourceVariable("this", "com.example.App", VariableKind.THIS, -1, new LineSpan(10, 15)),
                        new SourceVariable("x", "int", VariableKind.PARAM, 0, new LineSpan(10, 15))
                ),
                List.of(
                        new SourceStmt(12, StatementKind.RETURN, null)
                ),
                List.of(
                        new SourceExpr(new LineSpan(12, 12), IrExpr.canonicalKey("call", List.of("this", "helper", "x", "1")), "helper(x, true)")
                )
        );

        IrMethod ir = new IrMethod(
                key, 0,
                List.of(
                        new IrVariable("this", "com.example.App", VariableKind.THIS, -1, "this", 10),
                        new IrVariable("x", "int", VariableKind.PARAM, 0, "x", 10),
                        new IrVariable("$stack2", "int", VariableKind.TEMP, -1, null, 12)
                ),
                List.of(
                        new IrStmt(12, StatementKind.CALL, "$stack2", List.of("this", "x"), null,
                                new IrExpr("call", List.of("this", "#helper", "x", "#true")))
                ),
                "raw ir"
        );

        MappingReport report = new VariableMatcher().match(
                new SourceIndex(Map.of(key, source), List.of()),
                new IrIndex(Map.of(key, ir), List.of())
        );

        assertTrue(report.mappedByMethod().get(key).stream()
                .anyMatch(e -> e.irVariable().equals("$stack2") && e.srcVariable().equals("helper(x, true)")));
    }

    @Test
    void classifiesTemporaryInlineArrayFilledByAstoreAndPassedToCallAsSynthetic() {
        MethodKey key = MethodKey.of("com.example.App", "int", "run", List.of("int"));

        SourceMethod source = new SourceMethod(
                key, 10,
                List.of(
                        new SourceVariable("this", "com.example.App", VariableKind.THIS, -1, new LineSpan(10, 15)),
                        new SourceVariable("x", "int", VariableKind.PARAM, 0, new LineSpan(10, 15))
                ),
                List.of(new SourceStmt(12, StatementKind.RETURN, null)),
                List.of(new SourceExpr(new LineSpan(12, 12), "call:this,sum,x", "sum(x)"))
        );

        IrMethod ir = new IrMethod(
                key, 0,
                List.of(
                        new IrVariable("this", "com.example.App", VariableKind.THIS, -1, "this", 10),
                        new IrVariable("x", "int", VariableKind.PARAM, 0, "x", 10),
                        new IrVariable("$stack2", "int[]", VariableKind.TEMP, -1, null, 12)
                ),
                List.of(
                        new IrStmt(12, StatementKind.ASSIGN, "$stack2", List.of(), null,
                                new IrExpr("newarray", List.of())),
                        new IrStmt(12, StatementKind.ASSIGN, null, List.of("$stack2", "x"), null,
                                new IrExpr("astore", List.of("$stack2", "#0", "x"))),
                        new IrStmt(12, StatementKind.CALL, null, List.of("this", "$stack2"), null,
                                new IrExpr("call", List.of("this", "#sum", "$stack2")))
                ),
                "raw ir"
        );

        MappingReport report = new VariableMatcher().match(
                new SourceIndex(Map.of(key, source), List.of()),
                new IrIndex(Map.of(key, ir), List.of())
        );

        assertEquals(0, report.unmappedVariableCount());
        assertEquals(1, report.syntheticVariableCount());
    }

    @Test
    void classifiesWrapperTypeAndMatchExceptionAsSynthetic() {
        MethodKey key = MethodKey.of("com.example.App", "int", "run", List.of());

        SourceMethod source = new SourceMethod(
                key, 10,
                List.of(new SourceVariable("this", "com.example.App", VariableKind.THIS, -1, new LineSpan(10, 15))),
                List.of(new SourceStmt(12, StatementKind.RETURN, null)),
                List.of(new SourceExpr(new LineSpan(12, 12), "call:MethodType,methodType,int.class", "MethodType.methodType(int.class)"))
        );

        IrMethod ir = new IrMethod(
                key, 0,
                List.of(
                        new IrVariable("this", "com.example.App", VariableKind.THIS, -1, "this", 10),
                        new IrVariable("$stack2", "java.lang.Class", VariableKind.TEMP, -1, null, 12),
                        new IrVariable("$u3", "java.lang.MatchException", VariableKind.TEMP, -1, null, 13)
                ),
                List.of(
                        new IrStmt(12, StatementKind.FIELD_READ, "$stack2", List.of(), "TYPE",
                                new IrExpr("fget", List.of("#Integer", "#TYPE"))),
                        new IrStmt(13, StatementKind.ASSIGN, "$u3", List.of(), null,
                                new IrExpr("new", List.of("#MatchException", "#null", "#null")))
                ),
                "raw ir"
        );

        MappingReport report = new VariableMatcher().match(
                new SourceIndex(Map.of(key, source), List.of()),
                new IrIndex(Map.of(key, ir), List.of())
        );

        assertEquals(0, report.unmappedVariableCount());
        assertEquals(2, report.syntheticVariableCount());
    }

    @Test
    void classifiesInnerOuterLinkByDebugNameAsSynthetic() {
        MethodKey key = MethodKey.of("com.example.Outer$Inner", "void", "<init>", List.of("com.example.Outer"));

        SourceMethod source = new SourceMethod(
                key, 10,
                List.of(new SourceVariable("this", "com.example.Outer$Inner", VariableKind.THIS, -1, new LineSpan(10, 12))),
                List.of(),
                List.of()
        );

        IrMethod ir = new IrMethod(
                key, 0,
                List.of(
                        new IrVariable("v1", "com.example.Outer$Inner", VariableKind.THIS, -1, "this", 10),
                        new IrVariable("v2", "com.example.Outer", VariableKind.LOCAL, -1, "this$0", 10)
                ),
                List.of(),
                "raw ir"
        );

        MappingReport report = new VariableMatcher().match(
                new SourceIndex(Map.of(key, source), List.of()),
                new IrIndex(Map.of(key, ir), List.of())
        );

        assertEquals(0, report.unmappedVariableCount());
        assertEquals(1, report.syntheticVariableCount());
    }

    @Test
    void resolvesSameNameScopedCatchVariablesAndClassifiesThisDollarParamAsSynthetic() {
        MethodKey catchKey = MethodKey.of("com.example.App", "void", "handle", List.of());
        SourceMethod catchSource = new SourceMethod(
                catchKey, 10,
                List.of(
                        new SourceVariable("e", "java.io.IOException", VariableKind.LOCAL, -1, new LineSpan(12, 16)),
                        new SourceVariable("e", "java.lang.IllegalStateException", VariableKind.LOCAL, -1, new LineSpan(12, 16))
                ),
                List.of(),
                List.of()
        );
        IrMethod catchIr = new IrMethod(
                catchKey, 0,
                List.of(new IrVariable("e#1", "java.lang.Exception", VariableKind.LOCAL, -1, "e", 13)),
                List.of(),
                "raw ir"
        );
        MappingReport catchReport = new VariableMatcher().match(
                new SourceIndex(Map.of(catchKey, catchSource), List.of()),
                new IrIndex(Map.of(catchKey, catchIr), List.of())
        );
        assertEquals(0, catchReport.ambiguousVariableCount());
        assertEquals(1, catchReport.mappedVariableCount());
        assertEquals("e", catchReport.mappedByMethod().get(catchKey).get(0).srcVariable());

        MethodKey innerKey = MethodKey.of("com.example.Outer$Inner", "void", "<init>", List.of("com.example.Outer"));
        SourceMethod innerSource = new SourceMethod(
                innerKey, 20,
                List.of(
                        new SourceVariable("this", "com.example.Outer$Inner", VariableKind.THIS, -1, new LineSpan(20, 22)),
                        new SourceVariable("this$0", "com.example.Outer", VariableKind.PARAM, 0, new LineSpan(20, 22))
                ),
                List.of(),
                List.of()
        );
        IrMethod innerIr = new IrMethod(
                innerKey, 0,
                List.of(
                        new IrVariable("l0", "com.example.Outer$Inner", VariableKind.THIS, -1, null, 20),
                        new IrVariable("l1", "com.example.Outer", VariableKind.PARAM, 0, "this$0", 20)
                ),
                List.of(),
                "raw ir"
        );
        MappingReport innerReport = new VariableMatcher().match(
                new SourceIndex(Map.of(innerKey, innerSource), List.of()),
                new IrIndex(Map.of(innerKey, innerIr), List.of())
        );
        assertEquals(1, innerReport.mappedVariableCount());
        assertEquals(1, innerReport.syntheticVariableCount());
        assertEquals(0, innerReport.unmappedVariableCount());
    }

    @Test
    void classifiesSyntheticEnumAndUnnamedThisDollarParams() {
        MethodKey innerKey = MethodKey.of("com.example.Outer$Inner", "void", "<init>", List.of("com.example.Outer"));
        SourceMethod innerSource = new SourceMethod(
                innerKey, 10,
                List.of(
                        new SourceVariable("this", "com.example.Outer$Inner", VariableKind.THIS, -1, new LineSpan(10, 12)),
                        new SourceVariable("this$0", "com.example.Outer", VariableKind.PARAM, 0, new LineSpan(10, 12))
                ),
                List.of(),
                List.of()
        );
        IrMethod innerIr = new IrMethod(
                innerKey, 0,
                List.of(
                        new IrVariable("l0", "com.example.Outer$Inner", VariableKind.THIS, -1, null, 10),
                        new IrVariable("l1", "com.example.Outer", VariableKind.PARAM, 0, null, 10)
                ),
                List.of(),
                "raw ir"
        );
        MappingReport innerReport = new VariableMatcher().match(
                new SourceIndex(Map.of(innerKey, innerSource), List.of()),
                new IrIndex(Map.of(innerKey, innerIr), List.of())
        );
        assertEquals(0, innerReport.unmappedVariableCount());
        assertEquals(1, innerReport.syntheticVariableCount());

        MethodKey enumKey = MethodKey.of("com.example.Kind", "void", "<init>", List.of("java.lang.String", "int", "int"));
        SourceMethod enumSource = new SourceMethod(
                enumKey, 20,
                List.of(
                        new SourceVariable("this", "com.example.Kind", VariableKind.THIS, -1, new LineSpan(20, 22)),
                        new SourceVariable("code", "int", VariableKind.PARAM, 2, new LineSpan(20, 22))
                ),
                List.of(),
                List.of()
        );
        IrMethod enumIr = new IrMethod(
                enumKey, 0,
                List.of(
                        new IrVariable("l0", "com.example.Kind", VariableKind.THIS, -1, null, 20),
                        new IrVariable("l1", "java.lang.String", VariableKind.PARAM, 0, null, 20),
                        new IrVariable("l2", "int", VariableKind.PARAM, 1, null, 20),
                        new IrVariable("l3", "int", VariableKind.PARAM, 2, null, 20)
                ),
                List.of(),
                "raw ir"
        );
        MappingReport enumReport = new VariableMatcher().match(
                new SourceIndex(Map.of(enumKey, enumSource), List.of()),
                new IrIndex(Map.of(enumKey, enumIr), List.of())
        );
        assertEquals(0, enumReport.unmappedVariableCount());
        assertEquals(2, enumReport.syntheticVariableCount());
        assertEquals(2, enumReport.mappedVariableCount());
    }

    @Test
    void sanityCheckerAllowsNestedInlineArrayLiteralsButRejectsSemicolons() {
        assertTrue(LlmSanityChecker.checkOutputPurity("v1", "new int[][] { { 1, 2 }, { 3, 4 } }").isEmpty());
        assertTrue(LlmSanityChecker.checkOutputPurity("v1", "helper(new String[][] { { \"a;b\", \"c{d\" } })").isEmpty());
        assertTrue(LlmSanityChecker.checkOutputPurity("v1", "new int[] { 1, 2 }; bad()").isPresent());
        assertTrue(LlmSanityChecker.checkOutputPurity("v1", "new Runnable() { public void run() {} }").isPresent());
        assertTrue(LlmSanityChecker.checkOutputPurity("v1", "new int[] { int x = 1; }").isPresent());
    }

    @Test
    void statementOrderIgnoresNullTargetBranchesAndChecksTypeOnIndexFallback() {
        MethodKey key = MethodKey.of("com.example.App", "int", "orderCheck", List.of("int", "int"));
        SourceMethod source = new SourceMethod(
                key, 10,
                List.of(
                        new SourceVariable("a", "int", VariableKind.LOCAL, -1, new LineSpan(11, 13)),
                        new SourceVariable("b", "java.lang.String", VariableKind.LOCAL, -1, new LineSpan(11, 13))
                ),
                List.of(
                        new SourceStmt(11, StatementKind.ASSIGN, "a"),
                        new SourceStmt(11, StatementKind.ASSIGN, "b")
                ),
                List.of()
        );
        IrMethod ir = new IrMethod(
                key, 0,
                List.of(
                        new IrVariable("v1", "java.lang.String", VariableKind.TEMP, -1, null, 11),
                        new IrVariable("v2", "int", VariableKind.TEMP, -1, null, 11)
                ),
                List.of(
                        new IrStmt(11, StatementKind.ASSIGN, null, List.of(), null),
                        new IrStmt(11, StatementKind.ASSIGN, "v1", List.of(), null),
                        new IrStmt(11, StatementKind.ASSIGN, "v2", List.of(), null),
                        new IrStmt(11, StatementKind.ASSIGN, null, List.of(), null)
                ),
                "raw ir"
        );
        MappingReport report = new VariableMatcher().match(
                new SourceIndex(Map.of(key, source), List.of()),
                new IrIndex(Map.of(key, ir), List.of())
        );
        // type narrowing matches v1 -> b and v2 -> a cleanly despite null-target branch stmts
        assertEquals(2, report.mappedVariableCount());
        assertTrue(report.mappedByMethod().get(key).stream()
                .anyMatch(e -> e.irVariable().equals("v1") && e.srcVariable().equals("b")));
        assertTrue(report.mappedByMethod().get(key).stream()
                .anyMatch(e -> e.irVariable().equals("v2") && e.srcVariable().equals("a")));
    }

    @Test
    void copyPropagationWaitsForAllPhiOperandsToBeMapped() {
        MethodKey key = MethodKey.of("com.example.App", "int", "phiCheck", List.of("int"));
        SourceMethod source = new SourceMethod(
                key, 10,
                List.of(new SourceVariable("x", "int", VariableKind.PARAM, 0, new LineSpan(10, 14))),
                List.of(),
                List.of()
        );
        IrMethod ir = new IrMethod(
                key, 0,
                List.of(
                        new IrVariable("v1", "int", VariableKind.PARAM, 0, "x", 10),
                        new IrVariable("v2", "int", VariableKind.TEMP, -1, null, 11),
                        new IrVariable("v3", "int", VariableKind.TEMP, -1, null, 12)
                ),
                List.of(
                        new IrStmt(12, StatementKind.PHI, "v3", List.of("v1", "v2"), null)
                ),
                "raw ir"
        );
        MappingReport report = new VariableMatcher().match(
                new SourceIndex(Map.of(key, source), List.of()),
                new IrIndex(Map.of(key, ir), List.of())
        );
        // v2 is unmapped, so v3 must NOT prematurely propagate v1 -> x
        assertTrue(report.mappedByMethod().get(key).stream()
                .noneMatch(e -> e.irVariable().equals("v3")));
    }

    @Test
    void fieldAccessFallbackDoesNotOverrideAmbiguousThisVsSuperFieldRead() {
        MethodKey key = MethodKey.of("com.example.Sub", "int", "combine", List.of("int"));
        SourceMethod source = new SourceMethod(
                key, 10,
                List.of(
                        new SourceVariable("this", "com.example.Sub", VariableKind.THIS, -1, new LineSpan(10, 14)),
                        new SourceVariable("tier", "int", VariableKind.FIELD, -1, new LineSpan(10, 14)),
                        new SourceVariable("tier", "int", VariableKind.PARAM, 0, new LineSpan(10, 14))
                ),
                List.of(new SourceStmt(11, StatementKind.RETURN, null)),
                List.of(
                        new SourceExpr(new LineSpan(11, 11), "fget:this,tier", "this.tier"),
                        new SourceExpr(new LineSpan(11, 11), "fget:this,tier", "super.tier")
                )
        );
        IrMethod ir = new IrMethod(
                key, 0,
                List.of(
                        new IrVariable("this", "com.example.Sub", VariableKind.THIS, -1, "this", 10),
                        new IrVariable("$t1", "int", VariableKind.TEMP, -1, null, 11),
                        new IrVariable("$t2", "int", VariableKind.TEMP, -1, null, 11)
                ),
                List.of(
                        new IrStmt(11, StatementKind.FIELD_READ, "$t1", List.of("this"), "tier",
                                new IrExpr("fget", List.of("this", "#tier"))),
                        new IrStmt(11, StatementKind.FIELD_READ, "$t2", List.of("this"), "tier",
                                new IrExpr("fget", List.of("this", "#tier")))
                ),
                "raw ir"
        );
        MappingReport report = new VariableMatcher().match(
                new SourceIndex(Map.of(key, source), List.of()),
                new IrIndex(Map.of(key, ir), List.of())
        );
        assertEquals(2, report.ambiguousVariableCount());
    }

    @Test
    void disambiguatesShadowedThisAndSuperFieldReadsUsingOwnerClass() {
        MethodKey key = MethodKey.of("com.example.Sub", "int", "combine", List.of("int"));
        SourceMethod source = new SourceMethod(
                key, 10,
                List.of(
                        new SourceVariable("this", "com.example.Sub", VariableKind.THIS, -1, new LineSpan(10, 14)),
                        new SourceVariable("tier", "int", VariableKind.FIELD, -1, new LineSpan(10, 14)),
                        new SourceVariable("tier", "int", VariableKind.PARAM, 0, new LineSpan(10, 14))
                ),
                List.of(new SourceStmt(11, StatementKind.RETURN, null)),
                List.of(
                        new SourceExpr(new LineSpan(11, 11), "fget:this,tier", "this.tier"),
                        new SourceExpr(new LineSpan(11, 11), "fget:this,tier", "super.tier"),
                        new SourceExpr(new LineSpan(11, 11), "+:this.tier,super.tier", "this.tier + super.tier")
                )
        );
        IrMethod ir = new IrMethod(
                key, 0,
                List.of(
                        new IrVariable("this", "com.example.Sub", VariableKind.THIS, -1, "this", 10),
                        new IrVariable("$t1", "int", VariableKind.TEMP, -1, null, 11),
                        new IrVariable("$t2", "int", VariableKind.TEMP, -1, null, 11),
                        new IrVariable("$t3", "int", VariableKind.TEMP, -1, null, 11)
                ),
                List.of(
                        new IrStmt(11, StatementKind.FIELD_READ, "$t1", List.of("this"), "tier",
                                new IrExpr("fget", List.of("this", "#tier")), "com.example.Sub"),
                        new IrStmt(11, StatementKind.FIELD_READ, "$t2", List.of("this"), "tier",
                                new IrExpr("fget", List.of("this", "#tier")), "com.example.Base"),
                        new IrStmt(11, StatementKind.ASSIGN, "$t3", List.of("$t1", "$t2"), null,
                                new IrExpr("+", List.of("$t1", "$t2")))
                ),
                "raw ir"
        );

        MappingReport report = new VariableMatcher().match(
                new SourceIndex(Map.of(key, source), List.of()),
                new IrIndex(Map.of(key, ir), List.of())
        );

        assertEquals(0, report.ambiguousVariableCount());
        assertTrue(report.mappedByMethod().get(key).stream()
                .anyMatch(e -> e.irVariable().equals("$t1") && e.srcVariable().equals("this.tier")));
        assertTrue(report.mappedByMethod().get(key).stream()
                .anyMatch(e -> e.irVariable().equals("$t2") && e.srcVariable().equals("super.tier")));
        assertTrue(report.mappedByMethod().get(key).stream()
                .anyMatch(e -> e.irVariable().equals("$t3") && e.srcVariable().equals("this.tier + super.tier")));
    }

    @Test
    void disambiguatesQualifiedInterfaceSuperAndClassSuperCallsUsingOwnerClass() {
        MethodKey key = MethodKey.of("com.example.Impl", "int", "both", List.of());
        SourceMethod source = new SourceMethod(
                key, 20,
                List.of(new SourceVariable("this", "com.example.Impl", VariableKind.THIS, -1, new LineSpan(20, 25))),
                List.of(new SourceStmt(21, StatementKind.RETURN, null)),
                List.of(
                        new SourceExpr(new LineSpan(21, 21), "call:this,work", "Worker.super.work()"),
                        new SourceExpr(new LineSpan(21, 21), "call:this,work", "super.work()"),
                        new SourceExpr(new LineSpan(21, 21), "+:Worker.super.work(),super.work()", "Worker.super.work() + super.work()")
                )
        );
        IrMethod ir = new IrMethod(
                key, 0,
                List.of(
                        new IrVariable("this", "com.example.Impl", VariableKind.THIS, -1, "this", 20),
                        new IrVariable("$c1", "int", VariableKind.TEMP, -1, null, 21),
                        new IrVariable("$c2", "int", VariableKind.TEMP, -1, null, 21)
                ),
                List.of(
                        new IrStmt(21, StatementKind.CALL, "$c1", List.of("this"), null,
                                new IrExpr("call", List.of("this", "#work")), "com.example.Outer$Worker"),
                        new IrStmt(21, StatementKind.CALL, "$c2", List.of("this"), null,
                                new IrExpr("call", List.of("this", "#work")), "com.example.Base")
                ),
                "raw ir"
        );

        MappingReport report = new VariableMatcher().match(
                new SourceIndex(Map.of(key, source), List.of()),
                new IrIndex(Map.of(key, ir), List.of())
        );

        assertEquals(0, report.ambiguousVariableCount());
        assertTrue(report.mappedByMethod().get(key).stream()
                .anyMatch(e -> e.irVariable().equals("$c1") && e.srcVariable().equals("Worker.super.work()")));
        assertTrue(report.mappedByMethod().get(key).stream()
                .anyMatch(e -> e.irVariable().equals("$c2") && e.srcVariable().equals("super.work()")));
    }

    @Test
    void matchesUniqueSameLineBinaryConstantShapeWhenSubExpressionExpanded() {
        MethodKey key = MethodKey.of("com.example.App", "int", "step", List.of("int"));
        SourceMethod source = new SourceMethod(
                key, 10,
                List.of(
                        new SourceVariable("x", "int", VariableKind.PARAM, 0, new LineSpan(10, 14)),
                        new SourceVariable("idx", "int", VariableKind.LOCAL, -1, new LineSpan(11, 14))
                ),
                List.of(new SourceStmt(12, StatementKind.RETURN, null)),
                List.of(
                        new SourceExpr(new LineSpan(12, 12), "+:idx,1", "idx + 1"),
                        new SourceExpr(new LineSpan(12, 12), "<<:idx + 1,3", "(idx + 1) << 3")
                )
        );
        IrMethod ir = new IrMethod(
                key, 0,
                List.of(
                        new IrVariable("v1", "int", VariableKind.PARAM, 0, "x", 10),
                        new IrVariable("v2", "int", VariableKind.TEMP, -1, null, 11),
                        new IrVariable("v3", "int", VariableKind.TEMP, -1, null, 12)
                ),
                List.of(
                        new IrStmt(12, StatementKind.ASSIGN, "v3", List.of("v2"), null,
                                new IrExpr("+", List.of("v2", "#1")))
                ),
                "raw ir"
        );

        VariableMatcher.SingleMethodResult res = new VariableMatcher().matchSingleMethodWithSeeds(
                source, ir, Map.of("v1", "x", "v2", "x & 7")
        );

        assertTrue(res.entries().stream()
                .anyMatch(e -> e.irVariable().equals("v3") && e.srcVariable().equals("idx + 1")));
    }

    @Test
    void matchesTypedNewArrayExpressionsAndClassifiesCmplCmpgCmpAsSynthetic() {
        MethodKey key = MethodKey.of("com.example.App", "boolean", "allocAndCmp", List.of("double", "long"));
        SourceMethod source = new SourceMethod(
                key, 10,
                List.of(
                        new SourceVariable("d", "double", VariableKind.PARAM, 0, new LineSpan(10, 16)),
                        new SourceVariable("l", "long", VariableKind.PARAM, 1, new LineSpan(10, 16))
                ),
                List.of(new SourceStmt(12, StatementKind.RETURN, null)),
                List.of(
                        new SourceExpr(new LineSpan(12, 12), "newarray:byte", "new byte[] { 1 }"),
                        new SourceExpr(new LineSpan(12, 12), "newarray:String", "new String[] { \"a\" }")
                )
        );
        IrMethod ir = new IrMethod(
                key, 0,
                List.of(
                        new IrVariable("d", "double", VariableKind.PARAM, 0, "d", 10),
                        new IrVariable("l", "long", VariableKind.PARAM, 1, "l", 10),
                        new IrVariable("$arrByte", "byte[]", VariableKind.TEMP, -1, null, 12),
                        new IrVariable("$arrStr", "java.lang.String[]", VariableKind.TEMP, -1, null, 12),
                        new IrVariable("$cmp1", "byte", VariableKind.TEMP, -1, null, 12),
                        new IrVariable("$cmp2", "byte", VariableKind.TEMP, -1, null, 12)
                ),
                List.of(
                        new IrStmt(12, StatementKind.ASSIGN, "$arrByte", List.of(), null,
                                new IrExpr("newarray", List.of("#byte"))),
                        new IrStmt(12, StatementKind.ASSIGN, "$arrStr", List.of(), null,
                                new IrExpr("newarray", List.of("#String"))),
                        new IrStmt(12, StatementKind.ASSIGN, "$cmp1", List.of("d"), null,
                                new IrExpr("cmpl", List.of("d", "#0.0"))),
                        new IrStmt(12, StatementKind.ASSIGN, "$cmp2", List.of("l"), null,
                                new IrExpr("cmp", List.of("l", "#0")))
                ),
                "raw ir"
        );

        MappingReport report = new VariableMatcher().match(
                new SourceIndex(Map.of(key, source), List.of()),
                new IrIndex(Map.of(key, ir), List.of())
        );

        assertEquals(0, report.unmappedVariableCount());
        assertEquals(2, report.syntheticVariableCount());
        assertTrue(report.mappedByMethod().get(key).stream()
                .anyMatch(e -> e.irVariable().equals("$arrByte") && e.srcVariable().equals("new byte[] { 1 }")));
        assertTrue(report.mappedByMethod().get(key).stream()
                .anyMatch(e -> e.irVariable().equals("$arrStr") && e.srcVariable().equals("new String[] { \"a\" }")));
    }

    @Test
    void matchesWalaCatchAndUseSiteRecoveredDebugNames() {
        MethodKey key = MethodKey.of("com.example.App", "int", "catchAndUseSite", List.of("int"));
        SourceMethod source = new SourceMethod(
                key, 10,
                List.of(
                        new SourceVariable("x", "int", VariableKind.PARAM, 0, new LineSpan(10, 20)),
                        new SourceVariable("acc", "int", VariableKind.LOCAL, -1, new LineSpan(11, 20)),
                        new SourceVariable("ex", "java.io.IOException", VariableKind.LOCAL, -1, new LineSpan(15, 19))
                ),
                List.of(new SourceStmt(18, StatementKind.RETURN, null)),
                List.of()
        );
        IrMethod ir = new IrMethod(
                key, 0,
                List.of(
                        new IrVariable("v2", "int", VariableKind.PARAM, 0, "x", 10),
                        new IrVariable("v4", "int", VariableKind.LOCAL, -1, "acc", 14),
                        new IrVariable("v7", "java.lang.Throwable", VariableKind.LOCAL, -1, "ex", 15)
                ),
                List.of(new IrStmt(18, StatementKind.RETURN, null, List.of("v4"), null)),
                "raw ir"
        );

        MappingReport report = new VariableMatcher().match(
                new SourceIndex(Map.of(key, source), List.of()),
                new IrIndex(Map.of(key, ir), List.of())
        );

        assertEquals(3, report.mappedVariableCount());
        assertEquals(0, report.unmappedVariableCount());
        assertTrue(report.mappedByMethod().get(key).stream()
                .anyMatch(e -> e.irVariable().equals("v4") && e.srcVariable().equals("acc")));
        assertTrue(report.mappedByMethod().get(key).stream()
                .anyMatch(e -> e.irVariable().equals("v7") && e.srcVariable().equals("ex")));
    }

    @Test
    void validateFullSyntheticClaimChecksDebugNameType() {
        MethodKey key = MethodKey.of("com.example.App", "void", "slotReuse", List.of());
        SourceMethod source = new SourceMethod(
                key, 10,
                List.of(new SourceVariable("v", "int", VariableKind.LOCAL, -1, new LineSpan(11, 20))),
                List.of(),
                List.of()
        );
        IrMethod ir = new IrMethod(key, 0, List.of(), List.of(), "raw ir");

        // recycled slot holding an Object does not clash with in-scope int 'v'
        IrVariable recycledObj = new IrVariable("v#2", "java.lang.Object", VariableKind.LOCAL, -1, "v", 15);
        assertTrue(LlmSanityChecker.validateFullSyntheticClaim(source, ir, recycledObj, 15).isEmpty());

        // matching int local 'v' cannot be marked SYNTHETIC
        IrVariable realInt = new IrVariable("v#1", "int", VariableKind.LOCAL, -1, "v", 15);
        assertTrue(LlmSanityChecker.validateFullSyntheticClaim(source, ir, realInt, 15).isPresent());
    }
}
