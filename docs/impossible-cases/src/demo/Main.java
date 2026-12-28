package demo;

// Seven realistic Java methods where deterministic IR-to-source mapping fails
// or reports ambiguous ties across Soot, WALA, and Tai-e.
public class Main {

    sealed interface Expr permits Value, Pair {}
    record Value(int number) implements Expr {}
    record Pair(int tag, Expr inner) implements Expr {}

    static class BaseAnalyzer {
        int tier = 5;
    }

    static class Analyzer extends BaseAnalyzer {
        int tier = 2;

        // 1. Same-line mutation and dependent array reads (AMBIGUOUS + cascade).
        int parseStep(int[] values, int[][][] table, int index) {
            int first = values[index++] + (index = index + 1);
            int second = table[0][0][index - 1] + table[0][0][index - 2];
            return first + second;
        }

        // 2. Compile-time constant and copy folding (bytecode emits '31 * 1').
        int computeHash(int input) {
            final int prime = 31;
            int hash = 1;
            hash = prime * hash + input;
            return hash;
        }

        // 3. Java 21 nested record pattern switch (accessors, casts, and joins on one line).
        int evaluate(Expr expr) {
            return switch (expr) {
                case Pair(int tag, Value(int v)) -> tag + v;
                case Pair(int tag, Pair(int nested, Expr tail)) ->
                        tag + nested + (tail instanceof Value leaf ? leaf.number() : 0);
                case Value(int v) -> v;
            };
        }

        // 4. Multiple same-line updates to identical-type locals (AMBIGUOUS tie).
        int scoreOrder(int left, int right) {
            int total = (left = left + 2) + (right = right * 3) + (left ^ right);
            return total;
        }

        // 5. Field shadowing across parameter, this.tier, and super.tier on one line.
        int combineTiers(int tier) {
            int blended = this.tier + super.tier + tier;
            return blended * 2;
        }

        // 6. Multi-variable for-loop header with comma-separated updates (cascade).
        int stepCounters(int limit) {
            int sum = 0;
            for (int i = 0, j = limit; i < j; i++, j--) {
                sum += i + j;
            }
            return sum;
        }

        // 7. Two ternary assignments on one source line with identical types (AMBIGUOUS tie).
        int ternaryPair(int x, int y) {
            int high = x > y ? x : y; int low = x > y ? y : x;
            return high - low;
        }
    }

    public static void main(String[] args) {
        Analyzer analyzer = new Analyzer();
        int[] values = {3, 4, 5, 6};
        int[][][] table = {{{1, 2, 3}}};

        int r1 = analyzer.parseStep(values, table, 0);
        int r2 = analyzer.computeHash(r1);
        int r3 = analyzer.evaluate(new Pair(1, new Value(r2)));
        int r4 = analyzer.scoreOrder(r1, r3);
        int r5 = analyzer.combineTiers(r4);
        int r6 = analyzer.stepCounters(r5);
        int r7 = analyzer.ternaryPair(r6, r1);

        System.out.println(r1 + r2 + r3 + r4 + r5 + r6 + r7);
    }
}
