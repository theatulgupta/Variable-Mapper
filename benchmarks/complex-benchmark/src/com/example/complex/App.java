package com.example.complex;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.Serializable;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.IntUnaryOperator;

// custom runtime annotation placed on fields, params, locals, and types
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.FIELD, ElementType.PARAMETER, ElementType.LOCAL_VARIABLE, ElementType.TYPE_USE})
@interface InjectMeta { String value() default "bean"; }

public class App implements Serializable, Cloneable {
    private static final long serialVersionUID = 1L;
    private static int globalFactor;
    private static final ThreadLocal<Integer> CTX = ThreadLocal.withInitial(() -> 7);

    @InjectMeta("baseField")
    private volatile int base;
    private transient String tag;

    // static initializer with class literal load and local temp
    static {
        Class<?> selfClass = App.class;
        int clinitTemp = selfClass.getSimpleName().length();
        globalFactor = clinitTemp + CTX.get();
    }

    // instance initializer copied into every constructor
    { int initTemp = 1; this.base = initTemp; }

    // generic constructor with annotated parameter
    public <U extends CharSequence> App(@InjectMeta("ctorParam") int base, U tag) {
        this.base += base;
        this.tag = tag.toString();
    }

    public static void main(String[] args) throws Throwable {
        var app = new App(args.length + 1, "demo");

        int c1 = app.declarationsAndMessyFormatting(args.length + 1);
        int c2 = app.controlFlowAndMinifiedBranches(c1, app.tag);
        int c3 = app.loopsArraysAndLegacyCollections(c2);
        int c4 = app.typesCastsAndBitwise(c3);
        int c5 = app.exceptionsLegacyAndModernResources(c4);
        String c6 = app.methodsStreamsAndHandles(c5);
        int c7 = app.enterpriseOopAndPatterns(c5);

        System.out.println(c6 + ":" + c7);
    }

    // Category 1: declarations, messy formatting, all number bases, slot reuse
    public int declarationsAndMessyFormatting(
            App this,
            final int seed) {

        int /*mid-comment*/ a = seed, cStyleArr[] = {a, 4}, b = /*inline*/ cStyleArr[1];
        int $dollar_var = 0b1010_0101 + 077, \u0075nicodeVar = 0xFF_00;

        int same1=1;same1+=a;int same2=same1*2;{int inlineScoped=same2+$dollar_var;same2=inlineScoped+\u0075nicodeVar;}

        int chainA, chainB;
        chainA = chainB = same2;

        int multiLineSum =
                        chainA
                +
                    chainB
                        *
            globalFactor;

        @InjectMeta("localShadow") int base = this.base + multiLineSum;
        base++; --base; int inverted = ~(-base);

        // sibling blocks that reuse the same bytecode slot for int and String
        int result = inverted;
        { int slotReuseInt = result + 1; result = slotReuseInt; }
        { String slotReuseStr = "slot"; result += slotReuseStr.length(); }

        return result;
    }

    // Category 2: minified conditionals, classic/modern switches, labeled jumps
    public int controlFlowAndMinifiedBranches(int input, String mode) {
        int branchVal; if(input>20)branchVal=input-5;else if(input>10)branchVal=input+2;else branchVal=0;

        String checked;
        if ((checked = mode) != null)
            if (!checked.isEmpty())
                branchVal += checked.length();
            else
                branchVal -= 1;

        int picked = (branchVal % 2 == 0)
                ? (branchVal > 0 ? branchVal : 1)
                : -branchVal;

        int intSwitched;
        switch (picked & 3) {
            case 0: { int caseScoped = picked + 1; intSwitched = caseScoped; break; }
            case 1:
            case 2: intSwitched = picked + 2; break;
            default: intSwitched = picked; break;
        }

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

        int found = 0;
        outer:
        for (int row = 0; row < 2; row++) {
            for (int col = 0; col < 2; col++) {
                if (row == 0 && col == 0) continue outer;
                found = row + col;
                if (col == 1) break outer;
            }
        }
        return intSwitched + exprSwitched + found;
    }

    // Category 3: loops, raw-type Iterator loop, empty-body loop, and arrays
    @SuppressWarnings({"rawtypes", "unchecked"})
    public int loopsArraysAndLegacyCollections(int seed) {
        int[] lineArr = {seed, seed + 1, seed + 2};
        int[][] grid = new int[2][2];
        grid[0][1] = lineArr[0];
        int[][][] cube = new int[1][1][2];

        int idxPtr = 0, rhsAssign;
        lineArr[idxPtr++] += (rhsAssign = 3);
        cube[0][0][1] = grid[0][1] + lineArr.length + rhsAssign;

        int forAcc = 0;
        for (int i = 0, j = lineArr.length - 1; i < lineArr.length; i++, j--) forAcc += lineArr[i] - j;

        int arrayEachAcc = 0;
        for (int item : lineArr) arrayEachAcc += item;

        List<Integer> nums = List.of(1, 2, 3);
        int listEachAcc = 0;
        for (Integer num : nums) listEachAcc += num;

        List rawLegacyList = new ArrayList();
        rawLegacyList.add(Integer.valueOf(seed));
        int rawIterAcc = 0;
        for (Iterator it = rawLegacyList.iterator(); it.hasNext(); ) {
            Integer legacyElem = (Integer) it.next();
            rawIterAcc += legacyElem.intValue();
        }

        int wIdx = 0, whileAcc = 0;
        while (wIdx < 2) { whileAcc += cube[0][0][wIdx++]; }
        int spin = 0; while (++spin < 3);

        int down = 2;
        do { down--; } while (down > 0);

        return forAcc + arrayEachAcc + listEachAcc + rawIterAcc + whileAcc + spin + down;
    }

    // Category 4: all 8 primitives, wide slots, legacy StringBuffer vs modern concat
    public int typesCastsAndBitwise(int value) {
        boolean flag = (value & 1) == 0;
        byte bVal = (byte) (flag ? value : -value);
        short sVal = (short) (bVal + 1);
        char cVal = (char) ('A' + sVal);
        float fVal = cVal * 1.5f;
        Integer boxed = (int) fVal;
        int unboxed = boxed + 1;

        long wideLong = ((long) unboxed << 2) | (unboxed >>> 1) ^ (unboxed >> 1);
        double wideDouble = wideLong / 2.0;
        int narrowed = (int) wideDouble;

        Object raw = this.tag;
        String castText = raw instanceof String ? (String) raw : "";
        int patternLen = (raw instanceof String s && !s.isEmpty()) ? s.length() : 0;

        String legacyJoined = new StringBuffer().append(castText).append(patternLen).toString();
        String textBlock = """
                line1
                line2
                """;
        String modernJoined = legacyJoined + ":" + textBlock.length();

        return narrowed + modernJoined.length();
    }

    // Category 5: legacy try-finally cleanup, try-with-resources, multi-catch, synchronized, assert
    public int exceptionsLegacyAndModernResources(int value) throws IOException {
        int safeValue = 0;
        try {
            if (value < 0) throw new IllegalArgumentException("neg");
            safeValue = 100 / (value == 0 ? 1 : value);
        } catch (ArithmeticException | IllegalArgumentException ex) {
            safeValue = ex.getMessage() != null ? -1 : -2;
        } finally {
            safeValue += 1;
        }

        ByteArrayInputStream legacyStream = null;
        int legacyRead = 0;
        try {
            legacyStream = new ByteArrayInputStream(new byte[]{9});
            legacyRead = legacyStream.read();
        } finally {
            if (legacyStream != null) {
                legacyStream.close();
            }
        }

        final var preDeclaredStream = new ByteArrayInputStream(new byte[]{1, 2, 3});
        int modernRead;
        try (preDeclaredStream; var innerStream = new ByteArrayInputStream(new byte[]{4})) {
            modernRead = preDeclaredStream.read() + innerStream.read();
        }

        synchronized (this) {
            safeValue += legacyRead + modernRead;
        }

        assert safeValue != Integer.MIN_VALUE : "Invalid";
        return safeValue;
    }

    // Category 6: overloading, varargs, recursion, lambdas, method refs, MethodHandle, streams
    public String methodsStreamsAndHandles(int value) throws Throwable {
        String overInt = describe(value);
        String overText = describe("ok");
        int varargRes = firstAndCount(value, 2, 3);
        int fact = factorial(4);

        int captureOffset = 10;
        IntUnaryOperator bump = v -> v + captureOffset + this.base;
        int bumped = bump.applyAsInt(fact);

        IntUnaryOperator staticRef = Integer::bitCount;
        IntUnaryOperator boundRef = this::addBase;
        Function<String, Integer> unboundRef = String::length;
        IntFunction<int[]> arrCtorRef = int[]::new;
        int refScore = staticRef.applyAsInt(bumped) + boundRef.applyAsInt(1)
                + unboundRef.apply(overText) + arrCtorRef.apply(2).length;

        MethodHandle mh = MethodHandles.lookup().findVirtual(
                App.class, "addBase", MethodType.methodType(int.class, int.class));
        int mhRes = (int) mh.invokeExact(this, refScore);

        int streamResult = Optional.ofNullable(this.tag)
                .map(t -> List.of(t.length(), mhRes))
                .stream()
                .flatMap(List::stream)
                .filter(n -> n > 0)
                .mapToInt(Integer::intValue)
                .sum();

        return overInt + ":" + overText + ":" + varargRes + ":" + streamResult;
    }

    private int addBase(int x) { return x + this.base; }
    public String describe(int number) { return "n=" + number; }
    public String describe(String label) { return "s=" + label; }
    public static int firstAndCount(int... values) { return values[0] + values.length; }
    public static int factorial(int n) { return (n <= 1) ? 1 : n * factorial(n - 1); }

    // Category 7: bridge methods, inner access, proxies, enum switch, sealed records
    public int enterpriseOopAndPatterns(int value) {
        WeightedMetric concrete = new WeightedMetric(value);
        Measurable<Number> polyMetric = concrete;
        int polyScore = polyMetric.measure().intValue() + concrete.readHiddenAndSuperField();

        int intersectVal = evalIntersection(Integer.valueOf(polyScore));

        Priority priority = value > 10 ? Priority.HIGH : Priority.LOW;
        int enumScore;
        switch (priority) {
            case HIGH: enumScore = priority.applyBoost(5); break;
            case LOW:
            default: enumScore = priority.applyBoost(1); break;
        }

        PayloadNode payload = new NodeRecord(intersectVal, new LeafRecord(enumScore));
        int deconstructed = switch (payload) {
            case NodeRecord(int x, LeafRecord(int y)) when x > 0 -> x + y;
            case NodeRecord(int x, var next) -> x;
            case LeafRecord(int v) -> v;
        };

        InnerContext inner = this.new InnerContext(2);
        int innerVal = inner.mutateAndComputeWithPrivateOuter();

        int localCap = 3;
        class LocalHelper { int help(int v) { return v + localCap; } }
        Measurable<Integer> anonBean = new Measurable<Integer>() {
            int anonField;
            { anonField = new LocalHelper().help(App.this.base); }
            @Override public Integer measure() { return anonField; }
        };

        InvocationHandler aopAdvice = (proxy, method, args) ->
                method.getName().equals("measure") ? ((Integer) method.invoke(anonBean, args)) + 1 : 0;
        @SuppressWarnings("unchecked")
        Measurable<Integer> proxiedBean = (Measurable<Integer>) Proxy.newProxyInstance(
                Measurable.class.getClassLoader(), new Class<?>[]{Measurable.class}, aopAdvice);

        int built = new MetricBuilder()
                .start(scoreMetric(new WeightedMetric(value, 3)))
                .scale(proxiedBean.measure())
                .build();

        // chained field-of-field read and generic wrapper erasure (implicit checkcast)
        Node tail = new Node(built, null);
        Node head = new Node(innerVal, tail);
        int chainedField = head.next.val;
        Box<String> box = new Box<>(this.tag);
        String unboxedText = box.get();

        return deconstructed + chainedField + unboxedText.length();
    }

    private <T extends Number & Comparable<T>> int evalIntersection(T item) {
        return item.compareTo(item) == 0 ? item.intValue() : 0;
    }

    private int scoreMetric(Measurable<? extends Number> m) { return m.measure().intValue(); }

    class InnerContext {
        private final int factor;
        InnerContext(int factor) { this.factor = factor; }
        int mutateAndComputeWithPrivateOuter() {
            App.this.base += 1;
            return App.this.base * this.factor;
        }
    }

    interface Measurable<T extends Number> {
        T measure();
        default int defaultBoost(int in) { return privateHelper(in) + staticOffset(); }
        private int privateHelper(int x) { int helperLoc = x * 2; return helperLoc; }
        static int staticOffset() { return 1; }
    }

    interface Auditable {
        default int defaultBoost(int in) { return in + 10; }
    }

    abstract static class BaseMetric implements Measurable<Number> {
        protected int tier = 10;
        protected final int amount;
        protected BaseMetric(int amount) { this.amount = amount; }
        @Override public Number measure() { return amount; }
    }

    static class WeightedMetric extends BaseMetric implements Auditable {
        protected int tier = 20;
        private final int weight;

        WeightedMetric(int amount) { this(amount, 2); }
        WeightedMetric(int amount, int weight) { super(amount); this.weight = weight; }

        @Override
        public int defaultBoost(int in) {
            return super.defaultBoost(in) + Auditable.super.defaultBoost(in);
        }

        @Override
        public Integer measure() {
            int baseVal = super.measure().intValue();
            return defaultBoost(baseVal) * this.weight;
        }

        int readHiddenAndSuperField() { return this.tier + super.tier; }
    }

    static class MetricBuilder {
        private int total;
        MetricBuilder start(int initial) { this.total = initial; return this; }
        MetricBuilder scale(int factor) { this.total *= factor; return this; }
        int build() { return this.total; }
    }

    enum Priority {
        LOW(1),
        HIGH(10) {
            @Override int applyBoost(int val) { int highTemp = val + this.level; return highTemp * 2; }
        };
        final int level;
        Priority(int level) { this.level = level; }
        int applyBoost(int val) { return val + this.level; }
    }

    sealed interface PayloadNode permits NodeRecord, LeafRecord {}
    record NodeRecord(int x, PayloadNode next) implements PayloadNode {
        NodeRecord { x = Math.abs(x); }
    }
    record LeafRecord(int val) implements PayloadNode {}

    static class Node {
        final int val;
        final Node next;
        Node(int val, Node next) { this.val = val; this.next = next; }
    }

    static class Box<T> {
        private final T value;
        Box(T value) { this.value = value; }
        T get() { return this.value; }
    }

    // unreachable method for verifying call-graph filtering
    public int unreachableHelper(int ghost) { int copy = ghost * 2; return copy; }
}
