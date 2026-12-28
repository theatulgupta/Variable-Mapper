# Failing Deterministic Cases: `deterministic` vs `hybrid` vs `llm`

Generated directly from [`docs/impossible-cases/src/demo/Main.java`](impossible-cases/src/demo/Main.java) — **6/7 methods fail deterministically across Soot/WALA/Tai-e** (and `stepCounters` documents a WALA loop-phi bug that is now fixed deterministically). Zero benchmark names, zero personal paths.

## 1. Full 3-Mode Summary

| Mode | FW | Methods | Mapped | Same | Syn | Unm | Amb | Resolved | Time | Cost |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| `deterministic` | `soot` | 22 | 33 | 55 | 15 | **8** | **12** | **81.5%** | 0.8s | — |
| `deterministic` | `wala` | 22 | 91 | 0 | 16 | **11** | **14** | **78.4%** | 0.7s | — |
| `deterministic` | `taie` | 22 | 38 | 63 | 13 | **6** | **7** | **88.6%** | 0.5s | — |
| `hybrid` | `soot` | 22 | 52 | 55 | 13 | **2** | **1** | **97.3%** | 37.2s | $0.00320 |
| `hybrid` | `wala` | 22 | 112 | 0 | 15 | **4** | **1** | **95.7%** | 26.0s | $0.00257 |
| `hybrid` | `taie` | 22 | 47 | 63 | 13 | **4** | **0** | **96.5%** | 193.1s | $0.00169 |
| `llm` | `soot` | 22 | 52 | 55 | 16 | **0** | **0** | **100.0%** | 286.2s | $0.00741 |
| `llm` | `wala` | 22 | 110 | 0 | 22 | **0** | **0** | **100.0%** | 28.8s | $0.00726 |
| `llm` | `taie` | 22 | 48 | 63 | 16 | **0** | **0** | **100.0%** | 203.7s | $0.00647 |

> **Note:** All 9 runs finished with **`0` errors**. Simplified `hybrid` (sends all `AMBIGUOUS` ties and root `UNMAPPED` items, then unlocks downstream cascades automatically) cleared **5/6 failing methods to `100.0%`** across all three frameworks. Pure `llm` achieved **`100.0%`** (`0` unmapped, `0` ambiguous) on all three frameworks.

---

## Case 1: Same-Line Mutation & Dependent Array Cascade (`parseStep`)

```java
19 | int parseStep(int[] values, int[][][] table, int index) {
20 |     int first = values[index++] + (index = index + 1);
21 |     int second = table[0][0][index - 1] + table[0][0][index - 2];
22 |     return first + second;
23 | }
```

| FW | Line | IR Var | Det Status | Reason | Hybrid Result | LLM-Only Result |
|---|---:|---|---|---|---|---|
| `soot` | L21 | `$stack10` | `UNMAPPED` | no source expression matches '-:index + 1,1' at line 21 | `index - 1` | `index - 1` |
| `soot` | L21 | `$stack13` | `UNMAPPED` | no source expression matches '-:index + 1,2' at line 21 | `index - 2` | `index - 2` |
| `soot` | L21 | `$stack15` | `UNMAPPED` | operand '$stack13' not mapped yet | `table[0][0][index - 2]` | `table[0][0][index - 2]` |
| `soot` | L21 | `$stack16` | `UNMAPPED` | operand '$stack10' not mapped yet | `table[0][0][index - 1]` | `table[0][0][index - 1]` |
| `wala` | L20 | `v10` | `AMBIGUOUS` | multiple source assignment targets at line 20 | `first` | `first` |
| `wala` | L20 | `v9` | `AMBIGUOUS` | multiple source assignment targets at line 20 | `index` | `index` |
| `wala` | L21 | `v14` | `UNMAPPED` | operand 'v9' not mapped yet | `index - 1` | `index - 1` |
| `wala` | L21 | `v15` | `UNMAPPED` | operand 'v14' not mapped yet | `table[0][0][index - 1]` | `table[0][0][index - 1]` |
| `wala` | L21 | `v19` | `UNMAPPED` | operand 'v9' not mapped yet | `index - 2` | `index - 2` |
| `wala` | L21 | `v20` | `UNMAPPED` | operand 'v19' not mapped yet | `table[0][0][index - 2]` | `table[0][0][index - 2]` |

**Why deterministic cannot safely guess:** Two assignments (`first` and `index`) share line 20, creating ambiguous integer temps that cascade and block downstream array reads on line 21. In Soot, `$stack7` maps to `index + 1` instead of `index`, breaking the `-:index,1` and `-:index,2` lookups on line 21.

---

## Case 2: Compile-Time Constant & Copy Folding (`computeHash`)

```java
26 | int computeHash(int input) {
27 |     final int prime = 31;
28 |     int hash = 1;
29 |     hash = prime * hash + input;
30 |     return hash;
31 | }
```

| FW | Line | IR Var | Det Status | Reason | Hybrid Result | LLM-Only Result |
|---|---:|---|---|---|---|---|
| `wala` | L29 | `v6` | `UNMAPPED` | no source expression matches '*:31,1' at line 29 | `prime * hash` | `prime * hash` |

**Why deterministic cannot safely guess:** `javac` folds `final int prime = 31` and `int hash = 1` directly into `31 * 1` in bytecode, erasing the original source variable names from the IR instruction.

---

## Case 3: Java 21 Nested Record Pattern Switch (`evaluate`)

```java
34 | int evaluate(Expr expr) {
35 |     return switch (expr) {
36 |         case Pair(int tag, Value(int v)) -> tag + v;
37 |         case Pair(int tag, Pair(int nested, Expr tail)) ->
38 |                 tag + nested + (tail instanceof Value leaf ? leaf.number() : 0);
39 |         case Value(int v) -> v;
40 |     };
41 | }
```

| FW | Line | IR Var | Det Status | Reason | Hybrid Result | LLM-Only Result |
|---|---:|---|---|---|---|---|
| `soot` | L35 | `l14#11` | `UNMAPPED` | no source expression matches 'call:expr,number' at line 35 | `expr.number()` | `v` |
| `soot` | L35 | `l3` | `UNMAPPED` | no structured IR expression defines variable at line 35 | _unresolved_ | `SYNTHETIC` |
| `soot` | L36 | `$stack21` | `AMBIGUOUS` | multiple source assignment targets at line 36 | _unresolved_ | `SYNTHETIC` |
| `soot` | L36 | `l12` | `AMBIGUOUS` | multiple source assignment targets at line 36 | `tag` | `tag` |
| `soot` | L36 | `l14` | `AMBIGUOUS` | multiple source assignment targets at line 36 | `expr.inner()` | `expr.inner()` |
| `soot` | L36 | `l16` | `AMBIGUOUS` | multiple source assignment targets at line 36 | `v` | `nested` |
| `soot` | L36 | `l6` | `AMBIGUOUS` | multiple source assignment targets at line 36 | `(Value) expr.inner()` | `(Value) expr.inner()` |
| `soot` | L37 | `l8` | `AMBIGUOUS` | multiple source assignment targets at line 37 | `(Pair) expr.inner()` | `(Pair) expr.inner()` |
| `soot` | L38 | `$stack23` | `UNMAPPED` | operand 'l12' not mapped yet | _unresolved_ | `tag + nested` |
| `wala` | L36 | `v11` | `AMBIGUOUS` | multiple source assignment targets at line 36 | `tag` | `tag` |
| `wala` | L36 | `v17` | `AMBIGUOUS` | multiple source assignment targets at line 36 | `expr.inner()` | `SYNTHETIC` |
| `wala` | L36 | `v19` | `AMBIGUOUS` | multiple source assignment targets at line 36 | _unresolved_ | `SYNTHETIC` |
| `wala` | L36 | `v39` | `AMBIGUOUS` | multiple source assignment targets at line 36 | `(Value) expr.inner()` | `SYNTHETIC` |
| `wala` | L36 | `v41` | `AMBIGUOUS` | multiple source assignment targets at line 36 | `v` | `v` |
| `wala` | L36 | `v49` | `AMBIGUOUS` | multiple source assignment targets at line 36 | `tag + v` | `tag + v` |
| `wala` | L37 | `v27` | `AMBIGUOUS` | multiple source assignment targets at line 37 | `(Pair) expr.inner()` | `SYNTHETIC` |
| `wala` | L38 | `v32` | `UNMAPPED` | operand 'v11' not mapped yet | `tag + nested` | `tag + nested` |
| `wala` | L38 | `v38` | `UNMAPPED` | operand 'v32' not mapped yet | _unresolved_ | `tag + nested + (tail instanceof Value leaf ? leaf.number() : 0)` |
| `wala` | L39 | `v21` | `UNMAPPED` | RHS variables do not have proven mappings yet | _unresolved_ | `SYNTHETIC` |
| `wala` | L39 | `v45` | `UNMAPPED` | operand 'v47' not mapped yet | _unresolved_ | `SYNTHETIC` |
| `wala` | L39 | `v47` | `UNMAPPED` | operand 'v42' not mapped yet | _unresolved_ | `SYNTHETIC` |
| `taie` | L36 | `%v23` | `AMBIGUOUS` | multiple source assignment targets at line 36 | `((Pair) expr).inner()` | `expr.inner()` |
| `taie` | L36 | `%v24` | `AMBIGUOUS` | multiple source assignment targets at line 36 | `((Pair) expr).inner() instanceof Value` | `SYNTHETIC` |
| `taie` | L36 | `%v25` | `AMBIGUOUS` | multiple source assignment targets at line 36 | `(Value) ((Pair) expr).inner()` | `(Value) expr.inner()` |
| `taie` | L37 | `%v27` | `AMBIGUOUS` | multiple source assignment targets at line 37 | `(Pair) ((Pair) expr).inner()` | `(Pair) expr.inner()` |
| `taie` | L39 | `$13` | `UNMAPPED` | RHS variables do not have proven mappings yet | _unresolved_ | `SYNTHETIC` |
| `taie` | L39 | `%v33` | `UNMAPPED` | RHS variables do not have proven mappings yet | `leaf.number()` | `tail instanceof Value leaf ? leaf.number() : 0` |
| `taie` | L39 | `%v38` | `UNMAPPED` | no structured IR expression defines variable at line 39 | _unresolved_ | `SYNTHETIC` |
| `taie` | L39 | `%v39` | `UNMAPPED` | operand '%v40' not mapped yet | _unresolved_ | `SYNTHETIC` |
| `taie` | L39 | `%v40` | `UNMAPPED` | operand '%v38' not mapped yet | _unresolved_ | `SYNTHETIC` |

**Why deterministic cannot safely guess:** Pattern-switch desugaring packs `typeSwitch` dispatch, casts, record accessors, and branch joins onto lines 35–39, producing `no_src_expr`, `no_ir_expr`, `AMBIGUOUS`, and cascading failures across all three frameworks.

---

## Case 4: Multiple Same-Line Updates to Identical-Type Locals (`scoreOrder`)

```java
44 | int scoreOrder(int left, int right) {
45 |     int total = (left = left + 2) + (right = right * 3) + (left ^ right);
46 |     return total;
47 | }
```

| FW | Line | IR Var | Det Status | Reason | Hybrid Result | LLM-Only Result |
|---|---:|---|---|---|---|---|
| `soot` | L45 | `$stack6` | `AMBIGUOUS` | multiple source assignment targets at line 45 | `left ^ right` | `left ^ right` |
| `soot` | L45 | `$stack7` | `AMBIGUOUS` | multiple source assignment targets at line 45 | `left + right` | `left + 2 + right * 3` |
| `wala` | L45 | `v9` | `AMBIGUOUS` | multiple source assignment targets at line 45 | `(left + 2) + (right * 3)` | `left + 2 + right * 3` |
| `wala` | L45 | `v10` | `AMBIGUOUS` | multiple source assignment targets at line 45 | `(left + 2) ^ (right * 3)` | `left ^ right` |
| `wala` | L45 | `v11` | `AMBIGUOUS` | multiple source assignment targets at line 45 | `total` | `total` |
| `taie` | L45 | `%v8` | `AMBIGUOUS` | multiple source assignment targets at line 45 | `left + right` | `left + 2 + right * 3` |

**Why deterministic cannot safely guess:** Three integer assignments (`total`, `left`, `right`) occur on line 45 with identical types, so `StatementOrderRule` cannot safely break the tie without semantic reasoning.

---

## Case 5: Field Shadowing Across `this`, `super`, and Parameter (`combineTiers`)

```java
50 | int combineTiers(int tier) {
51 |     int blended = this.tier + super.tier + tier;
52 |     return blended * 2;
53 | }
```

| FW | Line | IR Var | Det Status | Reason | Hybrid Result | LLM-Only Result |
|---|---:|---|---|---|---|---|
| `soot` | L51 | `$stack3` | `AMBIGUOUS` | multiple source expressions match 'fget:this,tier' at line 51 | `super.tier` | `super.tier` |
| `soot` | L51 | `$stack4` | `AMBIGUOUS` | multiple source expressions match 'fget:this,tier' at line 51 | `this.tier` | `this.tier` |
| `soot` | L51 | `$stack5` | `UNMAPPED` | operand '$stack4' not mapped yet | `this.tier + super.tier` | `this.tier + super.tier` |
| `wala` | L51 | `v4` | `AMBIGUOUS` | multiple source expressions match 'fget:this,tier' at line 51 | `this.tier` | `this.tier` |
| `wala` | L51 | `v5` | `AMBIGUOUS` | multiple source expressions match 'fget:this,tier' at line 51 | `super.tier` | `super.tier` |
| `wala` | L51 | `v6` | `UNMAPPED` | operand 'v4' not mapped yet | `this.tier + super.tier` | `this.tier + super.tier` |
| `taie` | L51 | `%v3` | `AMBIGUOUS` | multiple source expressions match 'fget:this,tier' at line 51 | `this.tier` | `this.tier` |
| `taie` | L51 | `%v4` | `AMBIGUOUS` | multiple source expressions match 'fget:this,tier' at line 51 | `super.tier` | `super.tier` |
| `taie` | L51 | `%v5` | `UNMAPPED` | operand '%v3' not mapped yet | `this.tier + super.tier` | `this.tier + super.tier` |

**Why deterministic cannot safely guess:** `this.tier` and `super.tier` both normalize to the same expression key `fget:this,tier` on line 51; without distinguishing the declaring owner class, deterministic rules cannot resolve either field read, blocking the addition (`$stack5`, `v6`, `%v5`) by cascade.

---

## Case 6: Multi-Variable `for`-Loop Header Cascade (`stepCounters`) — _Resolved Deterministically After Fix_

```java
56 | int stepCounters(int limit) {
57 |     int sum = 0;
58 |     for (int i = 0, j = limit; i < j; i++, j--) {
59 |         sum += i + j;
60 |     }
61 |     return sum;
62 | }
```

> **Status:** Previously stalled on WALA (`v5` unmapped because `v12 = phi(v8, #0)` was missing from IR extraction). After adding `ir.iteratePhis()` in `WalaIrExtractor` and filtering `st.targetVar() != null` in `StatementOrderRule`, **all 3 frameworks now resolve `stepCounters` 100.0% deterministically** (`v12 -> i`, `v13 -> j`, `v11 -> sum`, `v8 -> i + 1`, `v10 -> j - 1`, `v5 -> i + j`, `v6 -> sum + i + j`).

---

## Case 7: Two Ternary Assignments on One Line (`ternaryPair`)

```java
65 | int ternaryPair(int x, int y) {
66 |     int high = x > y ? x : y; int low = x > y ? y : x;
67 |     return high - low;
68 | }
```

| FW | Line | IR Var | Det Status | Reason | Hybrid Result | LLM-Only Result |
|---|---:|---|---|---|---|---|
| `soot` | L66 | `$stack6` | `AMBIGUOUS` | multiple source assignment targets at line 66 | `low` | `low` |
| `soot` | L66 | `$stack9` | `AMBIGUOUS` | multiple source assignment targets at line 66 | `high` | `x > y ? x : y` |

**Why deterministic cannot safely guess:** Two identical-type `int` assignments (`high` and `low`) with mirrored ternary branches share line 66, creating an `AMBIGUOUS` tie for the lowered branch temps.
