package com.mapper.source;

import com.github.javaparser.StaticJavaParser;
import com.mapper.core.model.AnalysisRequest;
import com.mapper.core.model.MethodKey;
import com.mapper.core.model.SourceIndex;
import com.mapper.core.model.SourceMethod;
import com.mapper.core.model.SourceVariable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

// unit tests for Java source parsing, constant folding, and expression extraction
class JavaSourceAnalyzerTest {

    @Test
    void evaluatesCompileTimeMathAndBitwiseConstants() {
        assertEquals("1048576", ConstantExprEvaluator.tryEval(StaticJavaParser.parseExpression("1024 * 1024")));
        assertEquals("-4", ConstantExprEvaluator.tryEval(StaticJavaParser.parseExpression("~3")));
        assertEquals("6.283185307179586", ConstantExprEvaluator.tryEval(StaticJavaParser.parseExpression("2 * Math.PI")));
        assertEquals("255", ConstantExprEvaluator.tryEval(StaticJavaParser.parseExpression("0xFF")));
    }

    @Test
    void preservesSiblingScopesFieldShadowingMultiDimArraysAndParamOffsets(@TempDir Path tempDir) throws IOException {
        String code = """
                package com.example;
                public class Sample {
                    private String base = "field";
                    public int work(Sample this, int seed) {
                        int[][] grid = new int[2][2];
                        int base = seed + 1;
                        int inv = ~(-base);
                        { int s = 1; inv += s; }
                        { String s = "hi"; inv += s.length(); }
                        return inv + grid.length;
                    }
                    class Inner {
                        Inner(int factor) {}
                    }
                    enum Kind {
                        A(1);
                        Kind(int code) {}
                    }
                    record Rec(int x) {
                        Rec { x = Math.abs(x); }
                    }
                }
                """;
        Path pkgDir = tempDir.resolve("com/example");
        Files.createDirectories(pkgDir);
        Files.writeString(pkgDir.resolve("Sample.java"), code);

        AnalysisRequest req = new AnalysisRequest(
                tempDir, tempDir, tempDir, List.of(), "com.example.Sample", tempDir, "cha", false, true
        );
        SourceIndex map = new JavaSourceAnalyzer().analyze(req);

        // explicit 'Sample this' is skipped so 'seed' stays at param index 0
        MethodKey workKey = MethodKey.of("com.example.Sample", "int", "work", List.of("int"));
        SourceMethod workEv = map.find(workKey).orElseThrow();
        assertEquals("seed", workEv.findParam(0).orElseThrow().name());

        // 2D array type keeps primitive base instead of package prefix
        SourceVariable gridVar = workEv.findByNameInScope("grid", 6).get(0);
        assertEquals("int[][]", gridVar.type());

        // local 'int base' shadows 'String base' field inside work()
        SourceVariable shadowedBase = workEv.findByNameInScope("base", 7).get(0);
        assertEquals("int", shadowedBase.type());

        // both sibling scopes for 's' remain distinct
        assertEquals("int", workEv.findByNameInScope("s", 8).get(0).type());
        assertEquals("java.lang.String", workEv.findByNameInScope("s", 9).get(0).type());

        // bitwise complement ~(-base) emits XOR -1 key
        assertTrue(workEv.expressions().stream().anyMatch(e -> e.key().equals("^:-base,-1") && e.text().equals("~-base")));

        // non-static inner constructor shifts user param 'factor' to index 1 (after this$0)
        MethodKey innerCtor = MethodKey.of("com.example.Sample$Inner", "void", "<init>", List.of("com.example.Sample", "int"));
        SourceMethod innerEv = map.find(innerCtor).orElseThrow();
        assertEquals("factor", innerEv.findParam(1).orElseThrow().name());

        // enum constructor shifts user param 'code' to index 2 (after String name, int ordinal)
        MethodKey enumCtor = MethodKey.of("com.example.Sample$Kind", "void", "<init>", List.of("java.lang.String", "int", "int"));
        SourceMethod enumEv = map.find(enumCtor).orElseThrow();
        assertEquals("code", enumEv.findParam(2).orElseThrow().name());

        // record compact constructor records assignment statement
        MethodKey recCtor = MethodKey.of("com.example.Sample$Rec", "void", "<init>", List.of("int"));
        SourceMethod recEv = map.find(recCtor).orElseThrow();
        assertTrue(recEv.statements().stream().anyMatch(st -> "x".equals(st.targetVar())));
    }

    @Test
    void emitsThisReceiverForSuperCallsAndUnfoldedMathCallArgs(@TempDir Path tempDir) throws IOException {
        String code = """
                package com.example;
                public class Child implements Cloneable {
                    public Object copy(double val) throws CloneNotSupportedException {
                        double t = Math.tan(Math.PI / 2 * val);
                        return t > 0 ? super.clone() : null;
                    }
                }
                """;
        Path pkgDir = tempDir.resolve("com/example");
        Files.createDirectories(pkgDir);
        Files.writeString(pkgDir.resolve("Child.java"), code);

        AnalysisRequest req = new AnalysisRequest(
                tempDir, tempDir, tempDir, List.of(), "com.example.Child", tempDir, "cha", false, true
        );
        SourceIndex map = new JavaSourceAnalyzer().analyze(req);
        MethodKey key = MethodKey.of("com.example.Child", "java.lang.Object", "copy", List.of("double"));
        SourceMethod ev = map.find(key).orElseThrow();

        assertTrue(ev.expressions().stream().anyMatch(e -> e.key().equals("call:this,clone") && e.text().equals("super.clone()")));
        assertTrue(ev.expressions().stream().anyMatch(e -> e.key().equals("call:Math,tan,Math.PI / 2 * val")));
    }

    @Test
    void emitsBareIndexForArrayIncDecAndUnfoldedBinaryMath(@TempDir Path tempDir) throws IOException {
        String code = """
                package com.example;
                public class MathArr {
                    public double run(int[] buf, int pos, double val, double alpha) {
                        int a = buf[pos++];
                        int b = buf[++pos];
                        return a + b + alpha * Math.tan(Math.PI / 2 * val);
                    }
                }
                """;
        Path pkgDir = tempDir.resolve("com/example");
        Files.createDirectories(pkgDir);
        Files.writeString(pkgDir.resolve("MathArr.java"), code);

        AnalysisRequest req = new AnalysisRequest(
                tempDir, tempDir, tempDir, List.of(), "com.example.MathArr", tempDir, "cha", false, true
        );
        SourceIndex map = new JavaSourceAnalyzer().analyze(req);
        MethodKey key = MethodKey.of("com.example.MathArr", "double", "run", List.of("int[]", "int", "double", "double"));
        SourceMethod ev = map.find(key).orElseThrow();

        assertTrue(ev.expressionsAt(4).stream().anyMatch(e -> e.key().equals("aload:buf,pos")));
        assertTrue(ev.expressionsAt(5).stream().anyMatch(e -> e.key().equals("aload:buf,pos")));
        assertTrue(ev.expressions().stream().anyMatch(e -> e.key().equals("*:alpha,Math.tan(Math.PI / 2 * val)")));
    }

    @Test
    void matchesStaticImportedMethodCalls(@TempDir Path tempDir) throws IOException {
        String code = """
                package com.example;
                import static java.lang.Math.cos;
                import static java.lang.Math.toRadians;
                public class Trig {
                    public double shrink(double deg) {
                        return cos(toRadians(deg));
                    }
                }
                """;
        Path pkgDir = tempDir.resolve("com/example");
        Files.createDirectories(pkgDir);
        Files.writeString(pkgDir.resolve("Trig.java"), code);

        AnalysisRequest req = new AnalysisRequest(
                tempDir, tempDir, tempDir, List.of(), "com.example.Trig", tempDir, "cha", false, true
        );
        SourceIndex map = new JavaSourceAnalyzer().analyze(req);
        MethodKey key = MethodKey.of("com.example.Trig", "double", "shrink", List.of("double"));
        SourceMethod ev = map.find(key).orElseThrow();

        assertTrue(ev.expressions().stream().anyMatch(e -> e.key().equals("call:Math,toRadians,deg")));
        assertTrue(ev.expressions().stream().anyMatch(e -> e.key().equals("call:Math,cos,toRadians(deg)")));
    }

    @Test
    void foldsUnambiguousLocalFinalConstantsInMathAndCalls(@TempDir Path tempDir) throws IOException {
        String code = """
                package com.example;
                public class HashDemo {
                    public int compute(int value) {
                        final int prime = 31;
                        final int chunk = 1024 * 1024;
                        int result = 1;
                        result = prime * result + value;
                        return Math.min(chunk, result);
                    }
                }
                """;
        Path pkgDir = tempDir.resolve("com/example");
        Files.createDirectories(pkgDir);
        Files.writeString(pkgDir.resolve("HashDemo.java"), code);

        AnalysisRequest req = new AnalysisRequest(
                tempDir, tempDir, tempDir, List.of(), "com.example.HashDemo", tempDir, "cha", false, true
        );
        SourceIndex map = new JavaSourceAnalyzer().analyze(req);
        MethodKey key = MethodKey.of("com.example.HashDemo", "int", "compute", List.of("int"));
        SourceMethod ev = map.find(key).orElseThrow();

        assertTrue(ev.expressions().stream().anyMatch(e -> e.key().equals("*:31,result") && e.text().equals("prime * result")));
        assertTrue(ev.expressions().stream().anyMatch(e -> e.key().equals("call:Math,min,1048576,result")));
    }

    @Test
    void foldsInheritedInterfaceAndSuperclassConstants(@TempDir Path tempDir) throws IOException {
        String constIface = """
                package com.example;
                public interface Constants {
                    String NODE_SIG = "Lorg/example/Node;";
                    int TOKEN_COMMA = 109;
                }
                """;
        String child = """
                package com.example;
                public class Parser implements Constants {
                    public void parse() {
                        load(NODE_SIG);
                        readIf(TOKEN_COMMA);
                    }
                    void load(String s) {}
                    void readIf(int ch) {}
                }
                """;
        Path pkgDir = tempDir.resolve("com/example");
        Files.createDirectories(pkgDir);
        Files.writeString(pkgDir.resolve("Constants.java"), constIface);
        Files.writeString(pkgDir.resolve("Parser.java"), child);

        AnalysisRequest req = new AnalysisRequest(
                tempDir, tempDir, tempDir, List.of(), "com.example.Parser", tempDir, "cha", false, true
        );
        SourceIndex map = new JavaSourceAnalyzer().analyze(req);
        MethodKey key = MethodKey.of("com.example.Parser", "void", "parse", List.of());
        SourceMethod ev = map.find(key).orElseThrow();

        assertTrue(ev.expressions().stream().anyMatch(e -> e.key().equals("call:this,load,Lorg/example/Node;") && e.text().equals("load(NODE_SIG)")));
        assertTrue(ev.expressions().stream().anyMatch(e -> e.key().equals("call:this,readIf,109") && e.text().equals("readIf(TOKEN_COMMA)")));
    }

    @Test
    void foldsConstantsInsideCompoundMathAndEmitsRawArgsForStaticImports(@TempDir Path tempDir) throws IOException {
        String code = """
                package com.example;
                import static java.lang.Math.tan;
                public class ConstMath {
                    static final int OFFSET = 4;
                    static final int SHIFT = 3;
                    public double compute(int[] buf, int x, double val) {
                        int a = buf[OFFSET + 1];
                        int b = (1 << SHIFT) * x;
                        return a + b + tan(Math.PI / 2 * val);
                    }
                }
                """;
        Path pkgDir = tempDir.resolve("com/example");
        Files.createDirectories(pkgDir);
        Files.writeString(pkgDir.resolve("ConstMath.java"), code);

        AnalysisRequest req = new AnalysisRequest(
                tempDir, tempDir, tempDir, List.of(), "com.example.ConstMath", tempDir, "cha", false, true
        );
        SourceIndex map = new JavaSourceAnalyzer().analyze(req);
        MethodKey key = MethodKey.of("com.example.ConstMath", "double", "compute", List.of("int[]", "int", "double"));
        SourceMethod ev = map.find(key).orElseThrow();

        assertTrue(ev.expressions().stream().anyMatch(e -> e.key().equals("aload:buf,5")));
        assertTrue(ev.expressions().stream().anyMatch(e -> e.key().equals("*:8,x")));
        assertTrue(ev.expressions().stream().anyMatch(e -> e.key().equals("call:Math,tan,Math.PI / 2 * val")));
    }

    @Test
    void foldsCrossClassQualifiedAndStaticImportedConstants(@TempDir Path tempDir) throws IOException {
        String defs = """
                package com.example;
                public class Defs {
                    public static final int ROW = 41;
                    public static final int COMMA = 109;
                }
                """;
        String user = """
                package com.example;
                import static com.example.Defs.COMMA;
                public class User {
                    public void run() {
                        take(Defs.ROW);
                        readIf(COMMA);
                    }
                    void take(int v) {}
                    void readIf(int ch) {}
                }
                """;
        Path pkgDir = tempDir.resolve("com/example");
        Files.createDirectories(pkgDir);
        Files.writeString(pkgDir.resolve("Defs.java"), defs);
        Files.writeString(pkgDir.resolve("User.java"), user);

        AnalysisRequest req = new AnalysisRequest(
                tempDir, tempDir, tempDir, List.of(), "com.example.User", tempDir, "cha", false, true
        );
        SourceIndex map = new JavaSourceAnalyzer().analyze(req);
        MethodKey key = MethodKey.of("com.example.User", "void", "run", List.of());
        SourceMethod ev = map.find(key).orElseThrow();

        assertTrue(ev.expressions().stream().anyMatch(e -> e.key().equals("call:this,take,41") && e.text().equals("take(Defs.ROW)")));
        assertTrue(ev.expressions().stream().anyMatch(e -> e.key().equals("call:this,readIf,109") && e.text().equals("readIf(COMMA)")));
    }

    @Test
    void foldsStringConcatStaticFinalConstants(@TempDir Path tempDir) throws IOException {
        String code = """
                package com.example;
                public class Strings {
                    static final String PREFIX = "prepare.ch.";
                    static final String KEY = PREFIX + "weight";
                    static final int A = 2;
                    static final int B = 3;
                    static final int SUM = A + B;
                    public void run() {
                        read(KEY);
                        take(SUM);
                    }
                    void read(String k) {}
                    void take(int v) {}
                }
                """;
        Path pkgDir = tempDir.resolve("com/example");
        Files.createDirectories(pkgDir);
        Files.writeString(pkgDir.resolve("Strings.java"), code);

        AnalysisRequest req = new AnalysisRequest(
                tempDir, tempDir, tempDir, List.of(), "com.example.Strings", tempDir, "cha", false, true
        );
        SourceIndex map = new JavaSourceAnalyzer().analyze(req);
        MethodKey key = MethodKey.of("com.example.Strings", "void", "run", List.of());
        SourceMethod ev = map.find(key).orElseThrow();

        assertTrue(ev.expressions().stream().anyMatch(e -> e.key().equals("call:this,read,prepare.ch.weight") && e.text().equals("read(KEY)")));
        assertTrue(ev.expressions().stream().anyMatch(e -> e.key().equals("call:this,take,5") && e.text().equals("take(SUM)")));
    }

    @Test
    void prefersSamePackageConstantsInterfaceOverCollidingPackage(@TempDir Path tempDir) throws IOException {
        Path pkgA = tempDir.resolve("com/aaa");
        Path pkgB = tempDir.resolve("com/bbb");
        Files.createDirectories(pkgA);
        Files.createDirectories(pkgB);
        Files.writeString(pkgA.resolve("Constants.java"), """
                package com.aaa;
                public interface Constants { String SIG = "WRONG"; }
                """);
        Files.writeString(pkgB.resolve("Constants.java"), """
                package com.bbb;
                public interface Constants { String SIG = "Lorg/example/Good;"; }
                """);
        Files.writeString(pkgB.resolve("Node.java"), """
                package com.bbb;
                public class Node implements Constants {
                    public void run() { load(SIG); }
                    void load(String s) {}
                }
                """);

        AnalysisRequest req = new AnalysisRequest(
                tempDir, tempDir, tempDir, List.of(), "com.bbb.Node", tempDir, "cha", false, true
        );
        SourceIndex map = new JavaSourceAnalyzer().analyze(req);
        MethodKey key = MethodKey.of("com.bbb.Node", "void", "run", List.of());
        SourceMethod ev = map.find(key).orElseThrow();

        assertTrue(ev.expressions().stream().anyMatch(e -> e.key().equals("call:this,load,Lorg/example/Good;") && e.text().equals("load(SIG)")));
    }

    @Test
    void preservesBothThisAndSuperFieldReadsOnSameLine(@TempDir Path tempDir) throws IOException {
        Path pkg = tempDir.resolve("com/example");
        Files.createDirectories(pkg);
        Files.writeString(pkg.resolve("Hierarchy.java"), """
                package com.example;
                public class Hierarchy {
                    static class Base { int tier = 5; }
                    static class Sub extends Base {
                        int tier = 2;
                        int combine(int tier) {
                            return this.tier + super.tier + tier;
                        }
                    }
                }
                """);

        AnalysisRequest req = new AnalysisRequest(
                tempDir, tempDir, tempDir, List.of(), "com.example.Hierarchy", tempDir, "cha", false, true
        );
        SourceIndex map = new JavaSourceAnalyzer().analyze(req);
        MethodKey key = MethodKey.of("com.example.Hierarchy$Sub", "int", "combine", List.of("int"));
        SourceMethod ev = map.find(key).orElseThrow();

        assertTrue(ev.expressions().stream().anyMatch(e -> e.key().equals("fget:this,tier") && e.text().equals("this.tier")));
        assertTrue(ev.expressions().stream().anyMatch(e -> e.key().equals("fget:this,tier") && e.text().equals("super.tier")));
        assertTrue(ev.expressions().stream().anyMatch(e -> e.key().equals("+:this.tier,super.tier") && e.text().equals("this.tier + super.tier")));
    }

    @Test
    void extractsClassLiteralsPrimitiveWrapperTypeTypedNewArrayAndVerbatimPostfixArrayAccess(@TempDir Path tempDir) throws IOException {
        String code = """
                package com.example;
                public class LiteralsAndArrays {
                    public Object inspect(int[] values, int index) {
                        Class<?> c1 = String.class;
                        Class<?> c2 = int.class;
                        byte[] raw = new byte[] {
                            1, 2
                        };
                        int picked = values[index++];
                        int prev = values[index--];
                        return c1 != c2 ? raw : picked + prev;
                    }
                }
                """;
        Path pkgDir = tempDir.resolve("com/example");
        Files.createDirectories(pkgDir);
        Files.writeString(pkgDir.resolve("LiteralsAndArrays.java"), code);

        AnalysisRequest req = new AnalysisRequest(
                tempDir, tempDir, tempDir, List.of(), "com.example.LiteralsAndArrays", tempDir, "cha", false, true
        );
        SourceIndex map = new JavaSourceAnalyzer().analyze(req);
        MethodKey key = MethodKey.of("com.example.LiteralsAndArrays", "java.lang.Object", "inspect", List.of("int[]", "int"));
        SourceMethod ev = map.find(key).orElseThrow();

        assertTrue(ev.expressionsAt(4).stream()
                .anyMatch(e -> e.key().equals("class:String.class") && e.text().equals("String.class")));
        assertTrue(ev.expressionsAt(5).stream()
                .anyMatch(e -> e.key().equals("class:int.class") && e.text().equals("int.class")));
        assertTrue(ev.expressionsAt(5).stream()
                .anyMatch(e -> e.key().equals("fget:Integer,TYPE") && e.text().equals("int.class")));
        assertTrue(ev.expressionsAt(6).stream()
                .anyMatch(e -> e.key().equals("newarray:byte") && e.text().equals("new byte[] { 1, 2 }")));
        assertTrue(ev.expressionsAt(9).stream()
                .anyMatch(e -> e.key().equals("aload:values,index") && e.text().equals("values[index++]")));
        assertTrue(ev.expressionsAt(10).stream()
                .anyMatch(e -> e.key().equals("aload:values,index") && e.text().equals("values[index--]")));
    }
}
