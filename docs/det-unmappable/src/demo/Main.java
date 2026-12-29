package demo;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.List;
import java.util.Optional;

// Ten Java cases where deterministic IR-to-source mapping fails across Soot, WALA, or Tai-e.
public class Main {

    sealed interface Expr permits Value, Pair {}
    record Value(int number) implements Expr {}
    record Pair(int tag, Expr inner) implements Expr {}

    interface Measurable<T extends Number> {
        T measure();
    }

    static class WeightedMetric implements Measurable<Number> {
        private final int value;
        WeightedMetric(int value) { this.value = value; }
        public Number measure() { return value; }
        int readHiddenAndSuperField() { return value + 1; }
    }

    static int globalFactor = 3;

    // 1. Polymorphic reference aliasing (polyMetric collapses into concrete).
    static int polymorphicAlias(int value) {
        WeightedMetric concrete = new WeightedMetric(value);
        Measurable<Number> polyMetric = concrete;
        int polyScore = polyMetric.measure().intValue() + concrete.readHiddenAndSuperField();
        return polyScore;
    }

    // 2. Chained assignment alias collapse (chainA, chainB collapse into same2).
    static int chainedAlias(int same2) {
        int chainA, chainB;
        chainA = chainB = same2;
        int multiLineSum =
                        chainA
                +
                    chainB
                        *
            globalFactor;
        return multiLineSum;
    }

    // 3. Text block constant folding on a non-final local (Soot & WALA).
    static String textBlockFolding(String legacyJoined) {
        String textBlock = """
                line1
                line2
                """;
        String modernJoined = legacyJoined + ":" + textBlock.length();
        return modernJoined;
    }

    // 4. Streams, lambdas, and method references via invokedynamic (Tai-e).
    static int streamPipeline(String tag, int mhRes) {
        int streamResult = Optional.ofNullable(tag)
                .map(t -> List.of(t.length(), mhRes))
                .stream()
                .flatMap(List::stream)
                .filter(n -> n > 0)
                .mapToInt(Integer::intValue)
                .sum();
        return streamResult;
    }

    // 5. Ternary conditional phi-merge conflict (WALA).
    static byte ternaryPhiConflict(int value) {
        boolean flag = (value & 1) == 0;
        byte bVal = (byte) (flag ? value : -value);
        return bVal;
    }

    // 6. 3D array indexing with reused zero variable (Tai-e).
    static int cubeZeroReuse(int[][][] cube) {
        int idxPtr = 0;
        int wIdx = idxPtr;
        int whileAcc = idxPtr;
        while (wIdx < 2) { whileAcc += cube[0][0][wIdx++]; }
        return whileAcc;
    }

    // 7. Enhanced for-each loop lowering over List (Soot, WALA & Tai-e).
    static int enhancedForEachList() {
        List<Integer> nums = List.of(1, 2, 3);
        int listEachAcc = 0;
        for (Integer num : nums) listEachAcc += num;
        return listEachAcc;
    }

    // 8. Java 21 nested record pattern switch (Soot, WALA & Tai-e).
    static int evaluate(Expr expr) {
        return switch (expr) {
            case Pair(int tag, Value(int v)) -> tag + v;
            case Pair(int tag, Pair(int nested, Expr tail)) ->
                    tag + nested + (tail instanceof Value leaf ? leaf.number() : 0);
            case Value(int v) -> v;
        };
    }

    // 9. String switch desugaring with recycled slot name (Soot, synthetic-only).
    static int stringSwitchDesugar(String mode) {
        int strWeight;
        switch (mode) {
            case "demo": strWeight = 1; break;
            case "prod": strWeight = 2; break;
            default: strWeight = 0; break;
        }
        int exprSwitched = switch (strWeight) {
            case 1 -> 10;
            default -> { int yieldTemp = strWeight + 5; yield yieldTemp; }
        };
        return exprSwitched;
    }

    // 10. try-with-resources hidden exception handling (Soot & WALA, synthetic-only).
    static int tryWithResourcesHidden() throws IOException {
        final var preDeclaredStream = new ByteArrayInputStream(new byte[]{1, 2, 3});
        int modernRead;
        try (preDeclaredStream; var innerStream = new ByteArrayInputStream(new byte[]{4})) {
            modernRead = preDeclaredStream.read() + innerStream.read();
        }
        return modernRead;
    }

    public static void main(String[] args) throws IOException {
        int[][][] cube = {{{1, 2}}};
        int r1 = polymorphicAlias(4);
        int r2 = chainedAlias(r1);
        String r3 = textBlockFolding("ok");
        int r4 = streamPipeline(r3, r2);
        int r5 = ternaryPhiConflict(r4);
        int r6 = cubeZeroReuse(cube);
        int r7 = enhancedForEachList();
        int r8 = evaluate(new Pair(1, new Value(r7)));
        int r9 = stringSwitchDesugar("demo");
        int r10 = tryWithResourcesHidden();
        System.out.println(r1 + r2 + r4 + r5 + r6 + r7 + r8 + r9 + r10);
    }
}
