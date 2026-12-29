package com.mapper.source;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.expr.ArrayAccessExpr;
import com.github.javaparser.ast.expr.ArrayCreationExpr;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.BooleanLiteralExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.CharLiteralExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.DoubleLiteralExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.InstanceOfExpr;
import com.github.javaparser.ast.expr.IntegerLiteralExpr;
import com.github.javaparser.ast.expr.LongLiteralExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.TypePatternExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.mapper.core.model.IrExpr;
import com.mapper.core.model.LineSpan;
import com.mapper.core.model.SourceExpr;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

// reads Java source expressions (math, arrays, fields, calls, casts, and new) for expression matching
final class SourceExprExtractor {

    private SourceExprExtractor() {
    }

    // collects unique line-scoped expressions matching the IR op keys emitted by the adapters
    static List<SourceExpr> extract(
            CallableDeclaration<?> callable,
            Set<String> instanceFields,
            boolean isStatic,
            String ownerSimpleName,
            Map<String, String> staticImports,
            Map<String, String> inheritedConstants
    ) {
        Set<String> paramNames = new HashSet<>();
        callable.getParameters().forEach(p -> {
            String name = p.getNameAsString();
            if (!"this".equals(name) && !name.endsWith(".this")) {
                paramNames.add(name);
            }
        });
        return extractFromNode(callable, paramNames, instanceFields, isStatic, ownerSimpleName, staticImports, inheritedConstants);
    }

    // collects unique line-scoped expressions from any AST node (including record compact constructors)
    static List<SourceExpr> extractFromNode(
            Node root,
            Set<String> paramNames,
            Set<String> instanceFields,
            boolean isStatic,
            String ownerSimpleName,
            Map<String, String> staticImports
    ) {
        return extractFromNode(root, paramNames, instanceFields, isStatic, ownerSimpleName, staticImports, Map.of());
    }

    static List<SourceExpr> extractFromNode(
            Node root,
            Set<String> paramNames,
            Set<String> instanceFields,
            boolean isStatic,
            String ownerSimpleName,
            Map<String, String> staticImports,
            Map<String, String> inheritedConstants
    ) {
        Map<String, SourceExpr> unique = new LinkedHashMap<>();
        Set<String> localOrParamNames = new HashSet<>(paramNames);
        root.findAll(VariableDeclarationExpr.class).forEach(vde ->
                vde.getVariables().forEach(vd -> localOrParamNames.add(vd.getNameAsString())));

        Map<String, String> constFields = new LinkedHashMap<>(inheritedConstants);
        constFields.putAll(ConstantExprEvaluator.collectEnclosingConstants(root));
        // never fold an inherited/class constant when a parameter or local variable shadows that name
        paramNames.forEach(constFields::remove);
        Map<String, String> localConsts = ConstantExprEvaluator.collectLocalConstants(root, constFields);
        localOrParamNames.forEach(constFields::remove);
        constFields.putAll(localConsts);

        // binary arithmetic, bitwise, and shift expressions
        root.findAll(BinaryExpr.class).forEach(bin -> {
            String op = bin.getOperator().asString();
            String leftKey = keyOperand(bin.getLeft(), true, localOrParamNames);
            String rightKey = keyOperand(bin.getRight(), true, localOrParamNames);
            String text = displayOperand(bin.getLeft(), localOrParamNames) + " " + op + " " + displayOperand(bin.getRight(), localOrParamNames);
            add(unique, bin, IrExpr.canonicalKey(op, List.of(leftKey, rightKey)), text);
            // also emit unfolded operand keys so mapped sub-expressions (like Math.tan(Math.PI / 2 * val)) match by display text
            String rawLeft = keyOperand(bin.getLeft(), false, localOrParamNames);
            String rawRight = keyOperand(bin.getRight(), false, localOrParamNames);
            if (!rawLeft.equals(leftKey) || !rawRight.equals(rightKey)) {
                add(unique, bin, IrExpr.canonicalKey(op, List.of(rawLeft, rawRight)), text);
            }
            if (!constFields.isEmpty()) {
                String fl = foldConstExpr(bin.getLeft(), leftKey, constFields, paramNames);
                String fr = foldConstExpr(bin.getRight(), rightKey, constFields, paramNames);
                if (!fl.equals(leftKey) || !fr.equals(rightKey)) {
                    add(unique, bin, IrExpr.canonicalKey(op, List.of(fl, fr)), text);
                }
            }
        });

        // unary negation (-x) and increment/decrement expressions (x++, ++x, x--, --x)
        root.findAll(UnaryExpr.class).forEach(un -> {
            String innerKey = keyOperand(un.getExpression(), true, localOrParamNames);
            String innerText = displayOperand(un.getExpression(), localOrParamNames);
            switch (un.getOperator()) {
                case MINUS -> add(unique, un, IrExpr.canonicalKey("neg", List.of(innerKey)), "-" + innerText);
                case POSTFIX_INCREMENT, PREFIX_INCREMENT ->
                        add(unique, un, IrExpr.canonicalKey("+", List.of(innerKey, "1")), innerText + " + 1");
                case POSTFIX_DECREMENT, PREFIX_DECREMENT ->
                        add(unique, un, IrExpr.canonicalKey("-", List.of(innerKey, "1")), innerText + " - 1");
                case BITWISE_COMPLEMENT -> {
                    add(unique, un, IrExpr.canonicalKey("^", List.of(innerKey, "-1")), "~" + innerText);
                    add(unique, un, IrExpr.canonicalKey("~", List.of(innerKey)), "~" + innerText);
                }
                default -> {
                }
            }
        });

        // explicit reference/primitive cast expressions ((T) x)
        root.findAll(CastExpr.class).forEach(cast -> {
            String target = simpleTypeName(cast.getType().asString());
            String innerKey = keyOperand(cast.getExpression(), true, localOrParamNames);
            add(unique, cast, IrExpr.canonicalKey("cast", List.of(innerKey, target)), "(" + target + ") " + displayOperand(cast.getExpression(), localOrParamNames));
        });

        // instanceof checks and pattern-binding casts (e.g. a instanceof Number na)
        root.findAll(InstanceOfExpr.class).forEach(ioe -> {
            String innerKey = keyOperand(ioe.getExpression(), true, localOrParamNames);
            String innerText = displayOperand(ioe.getExpression(), localOrParamNames);
            String target = simpleTypeName(ioe.getType().asString());
            add(unique, ioe, IrExpr.canonicalKey("instanceof", List.of(innerKey, target)), innerText + " instanceof " + target);
            ioe.getPattern().ifPresent(pattern -> {
                if (pattern instanceof TypePatternExpr tp) {
                    String bindName = tp.getNameAsString();
                    add(unique, ioe, IrExpr.canonicalKey("cast", List.of(innerKey, target)), bindName);
                }
            });
        });

        // array element reads (arr[idx])
        root.findAll(ArrayAccessExpr.class).forEach(aa -> {
            String arrayKey = keyOperand(aa.getName(), true, localOrParamNames);
            String indexKey = keyOperand(aa.getIndex(), true, localOrParamNames);
            String text = displayOperand(aa.getName(), localOrParamNames) + "[" + displayOperand(aa.getIndex(), localOrParamNames) + "]";
            add(unique, aa, IrExpr.canonicalKey("aload", List.of(arrayKey, indexKey)), text);
            if (!constFields.isEmpty()) {
                String fi = foldConstExpr(aa.getIndex(), indexKey, constFields, paramNames);
                if (!fi.equals(indexKey)) {
                    add(unique, aa, IrExpr.canonicalKey("aload", List.of(arrayKey, fi)), text);
                }
            }
            // for arr[i++], arr[++i], arr[j--], arr[--j], bytecode reads the array using 'i'/'j' directly
            Expression idx = aa.getIndex();
            while (idx.isEnclosedExpr()) {
                idx = idx.asEnclosedExpr().getInner();
            }
            if (idx instanceof UnaryExpr un) {
                switch (un.getOperator()) {
                    case POSTFIX_INCREMENT, POSTFIX_DECREMENT -> {
                        String bareIdx = keyOperand(un.getExpression());
                        String opSuffix = un.getOperator() == UnaryExpr.Operator.POSTFIX_INCREMENT ? "++" : "--";
                        String verbatimText = displayOperand(aa.getName(), localOrParamNames)
                                + "[" + displayOperand(un.getExpression(), localOrParamNames) + opSuffix + "]";
                        add(unique, aa, IrExpr.canonicalKey("aload", List.of(arrayKey, bareIdx)), verbatimText);
                    }
                    case PREFIX_INCREMENT, PREFIX_DECREMENT -> {
                        String bareIdx = keyOperand(un.getExpression());
                        add(unique, aa, IrExpr.canonicalKey("aload", List.of(arrayKey, bareIdx)), text);
                    }
                    default -> {
                    }
                }
            }
        });

        // compound assignments like x += y expand to binary expressions in IR
        root.findAll(AssignExpr.class).forEach(assign -> {
            String op = compoundBinaryOp(assign.getOperator());
            if (op != null) {
                String leftKey = keyOperand(assign.getTarget(), true, localOrParamNames);
                String rightKey = keyOperand(assign.getValue(), true, localOrParamNames);
                String text = displayOperand(assign.getTarget(), localOrParamNames) + " " + op + " " + displayOperand(assign.getValue(), localOrParamNames);
                add(unique, assign, IrExpr.canonicalKey(op, List.of(leftKey, rightKey)), text);
                if (!constFields.isEmpty()) {
                    String fl = foldConstName(leftKey, constFields, paramNames);
                    String fr = foldConstName(rightKey, constFields, paramNames);
                    if (!fl.equals(leftKey) || !fr.equals(rightKey)) {
                        add(unique, assign, IrExpr.canonicalKey(op, List.of(fl, fr)), text);
                    }
                }
            }
        });

        // explicit array.length and obj.field (plus this.field when shadowed and super.field) reads
        root.findAll(FieldAccessExpr.class).forEach(fa -> {
            String scopeKey = keyOperand(fa.getScope());
            String scopeText = displayOperand(fa.getScope());
            String fieldName = fa.getNameAsString();
            boolean keepThisPrefix = fa.getScope().isThisExpr() && localOrParamNames.contains(fieldName);
            String text = (fa.getScope().isThisExpr() && !keepThisPrefix) ? fieldName : scopeText + "." + fieldName;
            if ("length".equals(fieldName)) {
                // emit both 'len' for arrays and 'fget' for real object fields named 'length'
                add(unique, fa, IrExpr.canonicalKey("len", List.of(scopeKey)), scopeText + ".length");
                add(unique, fa, IrExpr.canonicalKey("fget", List.of(scopeKey, fieldName)), text);
            } else {
                add(unique, fa, IrExpr.canonicalKey("fget", List.of(scopeKey, fieldName)), text);
                if (fa.getScope().isSuperExpr()) {
                    // bytecode getfield for super.field uses 'this' as the receiver
                    add(unique, fa, IrExpr.canonicalKey("fget", List.of("this", fieldName)), text);
                }
                // if scope is qualified like AVRSymbol.ADR, also match IR's short owner name (ADR)
                if (scopeKey.contains(".") && !scopeKey.contains("(") && !scopeKey.contains("[")) {
                    String shortOwner = scopeKey.substring(scopeKey.lastIndexOf('.') + 1);
                    add(unique, fa, IrExpr.canonicalKey("fget", List.of(shortOwner, fieldName)), text);
                }
            }
        });

        // array allocations (new byte[] { 1, 2, 3 }, new int[2][2]) for lexical grounding and newarray matching
        root.findAll(ArrayCreationExpr.class).forEach(ace -> {
            String text = ace.toString().replaceAll("\\s+", " ").trim();
            String elemType = simpleTypeName(ace.getElementType().asString());
            add(unique, ace, IrExpr.canonicalKey("newarray", List.of(elemType)), text);
            add(unique, ace, IrExpr.canonicalKey("newarray", List.of()), text);
        });

        // class literals (Foo.class, int.class -> Integer.TYPE in bytecode)
        root.findAll(ClassExpr.class).forEach(ce -> {
            String rawType = simpleTypeName(ce.getType().asString());
            String text = rawType + ".class";
            add(unique, ce, IrExpr.canonicalKey("class", List.of(text)), text);
            String boxed = primitiveWrapperSimpleName(rawType);
            if (boxed != null) {
                add(unique, ce, IrExpr.canonicalKey("fget", List.of(boxed, "TYPE")), text);
            }
        });

        // treat bare field reads as implicit this.field or Owner.FIELD (including static imports)
        if (!instanceFields.isEmpty()) {
            root.findAll(NameExpr.class).forEach(ne -> {
                String name = ne.getNameAsString();
                if (instanceFields.contains(name) && !paramNames.contains(name)) {
                    if (!isStatic) {
                        add(unique, ne, IrExpr.canonicalKey("fget", List.of("this", name)), name);
                    }
                    if (ownerSimpleName != null && !ownerSimpleName.isBlank()) {
                        add(unique, ne, IrExpr.canonicalKey("fget", List.of(ownerSimpleName, name)), name);
                    }
                }
            });
        }
        if (!staticImports.isEmpty()) {
            root.findAll(NameExpr.class).forEach(ne -> {
                String name = ne.getNameAsString();
                String owner = staticImports.get(name);
                if (owner != null && !paramNames.contains(name)) {
                    add(unique, ne, IrExpr.canonicalKey("fget", List.of(owner, name)), name);
                }
            });
        }

        // instance and static method calls matched by receiver, name, and normalized arguments
        root.findAll(MethodCallExpr.class).forEach(call -> {
            String methodName = call.getNameAsString();
            List<String> argKeys = call.getArguments().stream().map(SourceExprExtractor::keyOperand).toList();
            List<String> argTexts = call.getArguments().stream().map(SourceExprExtractor::displayOperand).toList();
            String argsJoined = String.join(", ", argTexts);

            if (call.getScope().isPresent()) {
                Expression scopeExpr = call.getScope().get();
                String scopeKey = keyOperand(scopeExpr);
                String scopeText = displayOperand(scopeExpr);
                List<String> operands = new ArrayList<>();
                operands.add(scopeKey);
                operands.add(methodName);
                operands.addAll(argKeys);
                String text = scopeText + "." + methodName + "(" + argsJoined + ")";
                // attach calls to the method name's line while preserving multi-line end span
                int startLine = call.getName().getBegin().map(p -> p.line).orElse(call.getBegin().map(p -> p.line).orElse(-1));
                int endLine = Math.max(startLine, call.getEnd().map(p -> p.line).orElse(startLine));
                addAtLine(unique, startLine, endLine, IrExpr.canonicalKey("call", operands), text);
                addFoldedCall(unique, startLine, operands, text, constFields, paramNames);
                // also emit unfolded arg keys so mapped sub-expressions (like Math.PI / 2 * val) match by display text
                List<String> rawArgKeys = call.getArguments().stream().map(SourceExprExtractor::rawKeyOperand).toList();
                if (!rawArgKeys.equals(argKeys)) {
                    List<String> rawOps = new ArrayList<>();
                    rawOps.add(scopeKey);
                    rawOps.add(methodName);
                    rawOps.addAll(rawArgKeys);
                    addAtLine(unique, startLine, endLine, IrExpr.canonicalKey("call", rawOps), text);
                }
                // bytecode compiles super.foo(...) as invokespecial on 'this'
                if (scopeExpr.isSuperExpr()) {
                    List<String> thisOps = new ArrayList<>(operands);
                    thisOps.set(0, "this");
                    addAtLine(unique, startLine, endLine, IrExpr.canonicalKey("call", thisOps), text);
                    addFoldedCall(unique, startLine, thisOps, text, constFields, paramNames);
                    if (!rawArgKeys.equals(argKeys)) {
                        List<String> rawThisOps = new ArrayList<>();
                        rawThisOps.add("this");
                        rawThisOps.add(methodName);
                        rawThisOps.addAll(rawArgKeys);
                        addAtLine(unique, startLine, endLine, IrExpr.canonicalKey("call", rawThisOps), text);
                    }
                }
            } else {
                String callText = methodName + "(" + argsJoined + ")";
                int callLine = call.getBegin().map(p -> p.line).orElse(-1);
                List<String> rawArgKeys = call.getArguments().stream().map(SourceExprExtractor::rawKeyOperand).toList();
                if (!isStatic) {
                    emitUnqualifiedCallKeys(unique, call, callLine, "this", methodName, argKeys, rawArgKeys, callText, constFields, paramNames);
                }
                if (ownerSimpleName != null && !ownerSimpleName.isBlank()) {
                    emitUnqualifiedCallKeys(unique, call, callLine, ownerSimpleName, methodName, argKeys, rawArgKeys, callText, constFields, paramNames);
                }
                // also match single-member static imports like 'import static java.lang.Math.cos;'
                String importedOwner = staticImports.get(methodName);
                if (importedOwner != null) {
                    emitUnqualifiedCallKeys(unique, call, callLine, importedOwner, methodName, argKeys, rawArgKeys, callText, constFields, paramNames);
                }
            }
        });

        // object allocations (new Foo(...)) so inline args and fluent chain heads can map cleanly
        root.findAll(ObjectCreationExpr.class).forEach(oce -> {
            String typeName = simpleTypeName(oce.getType().asString());
            int oceLine = oce.getBegin().map(p -> p.line).orElse(-1);
            List<String> argKeys = oce.getArguments().stream()
                    .map(arg -> foldConstExpr(arg, keyOperand(arg), constFields, paramNames))
                    .toList();
            List<String> rawArgKeys = oce.getArguments().stream().map(SourceExprExtractor::rawKeyOperand).toList();
            List<String> argTexts = oce.getArguments().stream().map(SourceExprExtractor::displayOperand).toList();
            String text = "new " + typeName + "(" + String.join(", ", argTexts) + ")";
            add(unique, oce, IrExpr.canonicalKey("new", List.of(typeName)), text);
            // also emit arg-qualified key so multiple new Foo(...) calls on one line stay distinct
            if (!argKeys.isEmpty()) {
                List<String> withArgs = new ArrayList<>();
                withArgs.add(typeName);
                withArgs.addAll(argKeys);
                add(unique, oce, IrExpr.canonicalKey("new", withArgs), text);
                addFoldedCall(unique, oceLine, withArgs, text, constFields, paramNames);
                if (!rawArgKeys.equals(argKeys)) {
                    List<String> rawWithArgs = new ArrayList<>();
                    rawWithArgs.add(typeName);
                    rawWithArgs.addAll(rawArgKeys);
                    addAtLine(unique, oceLine, oceLine, IrExpr.canonicalKey("new", rawWithArgs), text);
                }
            }
        });

        return new ArrayList<>(unique.values());
    }

    private static void emitUnqualifiedCallKeys(
            Map<String, SourceExpr> unique,
            Node call,
            int callLine,
            String owner,
            String methodName,
            List<String> argKeys,
            List<String> rawArgKeys,
            String callText,
            Map<String, String> constFields,
            Set<String> paramNames
    ) {
        List<String> operands = new ArrayList<>(2 + argKeys.size());
        operands.add(owner);
        operands.add(methodName);
        operands.addAll(argKeys);
        add(unique, call, IrExpr.canonicalKey("call", operands), callText);
        addFoldedCall(unique, callLine, operands, callText, constFields, paramNames);
        // also emit unfolded arg keys so mapped sub-expressions (like cos(Math.PI / 2 * val)) match by display text
        if (!rawArgKeys.equals(argKeys)) {
            List<String> rawOps = new ArrayList<>(2 + rawArgKeys.size());
            rawOps.add(owner);
            rawOps.add(methodName);
            rawOps.addAll(rawArgKeys);
            add(unique, call, IrExpr.canonicalKey("call", rawOps), callText);
        }
    }

    private static String foldConstExpr(Expression expr, String fallbackKey, Map<String, String> constFields, Set<String> paramNames) {
        String evaled = ConstantExprEvaluator.tryEval(expr, constFields);
        if (evaled != null) {
            return evaled;
        }
        return foldConstName(fallbackKey, constFields, paramNames);
    }

    private static String foldConstName(String operand, Map<String, String> constFields, Set<String> paramNames) {
        if (paramNames.contains(operand)) {
            return operand;
        }
        return constFields.getOrDefault(operand, operand);
    }

    // emits a second 'call' key with compile-time static final constants substituted for matching bytecode literals
    private static void addFoldedCall(
            Map<String, SourceExpr> unique,
            int line,
            List<String> operands,
            String text,
            Map<String, String> constFields,
            Set<String> paramNames
    ) {
        if (constFields.isEmpty() || operands.size() <= 2) {
            return;
        }
        boolean changed = false;
        List<String> folded = new ArrayList<>(operands.size());
        folded.add(operands.get(0));
        folded.add(operands.get(1));
        for (int i = 2; i < operands.size(); i++) {
            String op = operands.get(i);
            String rep = foldConstName(op, constFields, paramNames);
            if (!rep.equals(op)) {
                changed = true;
            }
            folded.add(rep);
        }
        if (changed) {
            addAtLine(unique, line, line, IrExpr.canonicalKey("call", folded), text);
        }
    }

    private static void add(Map<String, SourceExpr> unique, Node node, String key, String text) {
        int start = node.getBegin().map(p -> p.line).orElse(-1);
        int end = node.getEnd().map(p -> p.line).orElse(start);
        addAtLine(unique, start, end, key, text);
    }

    private static void addAtLine(Map<String, SourceExpr> unique, int start, int end, String key, String text) {
        if (start <= 0) {
            return;
        }
        // include display text in dedup key so distinct expressions sharing one canonical key (e.g. this.tier vs super.tier) both stay
        unique.putIfAbsent(start + "|" + key + "|" + text, new SourceExpr(new LineSpan(start, Math.max(start, end)), key, text));
    }

    private static String simpleTypeName(String raw) {
        int genericIdx = raw.indexOf('<');
        String stripped = genericIdx >= 0 ? raw.substring(0, genericIdx) : raw;
        int dotIdx = stripped.lastIndexOf('.');
        String simple = dotIdx >= 0 ? stripped.substring(dotIdx + 1) : stripped;
        int dollarIdx = simple.lastIndexOf('$');
        return dollarIdx >= 0 ? simple.substring(dollarIdx + 1) : simple;
    }

    private static String compoundBinaryOp(AssignExpr.Operator operator) {
        return switch (operator) {
            case PLUS -> "+";
            case MINUS -> "-";
            case MULTIPLY -> "*";
            case DIVIDE -> "/";
            case REMAINDER -> "%";
            case BINARY_AND -> "&";
            case BINARY_OR -> "|";
            case XOR -> "^";
            case LEFT_SHIFT -> "<<";
            case SIGNED_RIGHT_SHIFT -> ">>";
            case UNSIGNED_RIGHT_SHIFT -> ">>>";
            default -> null;
        };
    }

    // builds the matching key operand aligned with IR literals (unquoted strings, char code points, no f/d/l suffix)
    private static String keyOperand(Expression expr) {
        return keyOperand(expr, true, Set.of());
    }

    // builds the key operand without folding compile-time math constants (matches mapped sub-expression display text)
    private static String rawKeyOperand(Expression expr) {
        return keyOperand(expr, false, Set.of());
    }

    private static String keyOperand(Expression expr, boolean foldConstants, Set<String> localOrParamNames) {
        while (expr.isEnclosedExpr()) {
            expr = expr.asEnclosedExpr().getInner();
        }
        // fold compile-time constant math (e.g. 2 * Math.PI -> 6.283185307179586, 1024 * 1024 -> 1048576)
        if (foldConstants && (expr instanceof BinaryExpr || expr instanceof FieldAccessExpr || expr instanceof CastExpr || expr instanceof UnaryExpr)) {
            String folded = ConstantExprEvaluator.tryEval(expr);
            if (folded != null) {
                return folded;
            }
        }
        if (expr instanceof BooleanLiteralExpr bool) {
            return bool.getValue() ? "1" : "0";
        }
        if (expr instanceof StringLiteralExpr str) {
            return str.asString();
        }
        if (expr instanceof CharLiteralExpr ch) {
            return String.valueOf((int) ch.asChar());
        }
        if (expr instanceof IntegerLiteralExpr intel) {
            return parseIntLike(intel.getValue());
        }
        if (expr instanceof DoubleLiteralExpr dbl) {
            return stripNumericSuffix(dbl.getValue());
        }
        if (expr instanceof LongLiteralExpr lng) {
            return parseLongLike(lng.getValue());
        }
        if (expr instanceof UnaryExpr un) {
            String inner = keyOperand(un.getExpression(), foldConstants, localOrParamNames);
            return switch (un.getOperator()) {
                case MINUS -> "-" + inner;
                case BITWISE_COMPLEMENT -> "~" + inner;
                case POSTFIX_INCREMENT, PREFIX_INCREMENT -> inner + " + 1";
                case POSTFIX_DECREMENT, PREFIX_DECREMENT -> inner + " - 1";
                default -> un.getOperator().asString() + inner;
            };
        }
        if (expr instanceof CastExpr cast) {
            return "(" + simpleTypeName(cast.getType().asString()) + ") " + keyOperand(cast.getExpression(), foldConstants, localOrParamNames);
        }
        if (expr instanceof BinaryExpr bin) {
            return keyOperand(bin.getLeft(), foldConstants, localOrParamNames) + " " + bin.getOperator().asString() + " " + keyOperand(bin.getRight(), foldConstants, localOrParamNames);
        }
        if (expr instanceof ArrayAccessExpr aa) {
            return keyOperand(aa.getName(), foldConstants, localOrParamNames) + "[" + keyOperand(aa.getIndex(), foldConstants, localOrParamNames) + "]";
        }
        if (expr instanceof FieldAccessExpr fa) {
            String fieldName = fa.getNameAsString();
            if (fa.getScope().isThisExpr()) {
                return localOrParamNames.contains(fieldName) ? "this." + fieldName : fieldName;
            }
            return keyOperand(fa.getScope(), foldConstants, localOrParamNames) + "." + fieldName;
        }
        if (expr instanceof MethodCallExpr mc) {
            String args = String.join(", ", mc.getArguments().stream().map(a -> keyOperand(a, foldConstants, localOrParamNames)).toList());
            if (mc.getScope().isPresent()) {
                return keyOperand(mc.getScope().get(), foldConstants, localOrParamNames) + "." + mc.getNameAsString() + "(" + args + ")";
            }
            return mc.getNameAsString() + "(" + args + ")";
        }
        if (expr instanceof ClassExpr ce) {
            return simpleTypeName(ce.getType().asString()) + ".class";
        }
        if (expr instanceof ArrayCreationExpr ace) {
            return ace.toString().replaceAll("\\s+", " ").trim();
        }
        if (expr instanceof ObjectCreationExpr oce) {
            String args = String.join(", ", oce.getArguments().stream().map(a -> keyOperand(a, foldConstants, localOrParamNames)).toList());
            return "new " + simpleTypeName(oce.getType().asString()) + "(" + args + ")";
        }
        return expr.toString().replaceAll("\\s+", "");
    }

    private static String primitiveWrapperSimpleName(String primitive) {
        return switch (primitive) {
            case "boolean" -> "Boolean";
            case "byte" -> "Byte";
            case "short" -> "Short";
            case "char" -> "Character";
            case "int" -> "Integer";
            case "long" -> "Long";
            case "float" -> "Float";
            case "double" -> "Double";
            case "void" -> "Void";
            default -> null;
        };
    }

    // builds the readable source text shown in published mapping output
    private static String displayOperand(Expression expr) {
        return displayOperand(expr, Set.of());
    }

    private static String displayOperand(Expression expr, Set<String> localOrParamNames) {
        while (expr.isEnclosedExpr()) {
            expr = expr.asEnclosedExpr().getInner();
        }
        if (expr instanceof UnaryExpr un) {
            String inner = displayOperand(un.getExpression(), localOrParamNames);
            return switch (un.getOperator()) {
                case MINUS -> "-" + inner;
                case BITWISE_COMPLEMENT -> "~" + inner;
                case POSTFIX_INCREMENT, PREFIX_INCREMENT -> inner + " + 1";
                case POSTFIX_DECREMENT, PREFIX_DECREMENT -> inner + " - 1";
                default -> un.getOperator().asString() + inner;
            };
        }
        if (expr instanceof CastExpr cast) {
            return "(" + simpleTypeName(cast.getType().asString()) + ") " + displayOperand(cast.getExpression(), localOrParamNames);
        }
        if (expr instanceof BinaryExpr bin) {
            return displayOperand(bin.getLeft(), localOrParamNames) + " " + bin.getOperator().asString() + " " + displayOperand(bin.getRight(), localOrParamNames);
        }
        if (expr instanceof ArrayAccessExpr aa) {
            return displayOperand(aa.getName(), localOrParamNames) + "[" + displayOperand(aa.getIndex(), localOrParamNames) + "]";
        }
        if (expr instanceof FieldAccessExpr fa) {
            String fieldName = fa.getNameAsString();
            if (fa.getScope().isThisExpr()) {
                return localOrParamNames.contains(fieldName) ? "this." + fieldName : fieldName;
            }
            return displayOperand(fa.getScope(), localOrParamNames) + "." + fieldName;
        }
        if (expr instanceof MethodCallExpr mc) {
            String args = String.join(", ", mc.getArguments().stream().map(a -> displayOperand(a, localOrParamNames)).toList());
            if (mc.getScope().isPresent()) {
                return displayOperand(mc.getScope().get(), localOrParamNames) + "." + mc.getNameAsString() + "(" + args + ")";
            }
            return mc.getNameAsString() + "(" + args + ")";
        }
        if (expr instanceof ObjectCreationExpr oce) {
            String args = String.join(", ", oce.getArguments().stream().map(SourceExprExtractor::displayOperand).toList());
            return "new " + simpleTypeName(oce.getType().asString()) + "(" + args + ")";
        }
        return expr.toString().replaceAll("\\s+", " ").trim();
    }

    private static String parseIntLike(String raw) {
        String s = raw.trim().replace("_", "");
        try {
            if (s.startsWith("0x") || s.startsWith("0X")) {
                return Integer.toString(Integer.parseUnsignedInt(s.substring(2), 16));
            }
            if (s.startsWith("0b") || s.startsWith("0B")) {
                return Integer.toString(Integer.parseUnsignedInt(s.substring(2), 2));
            }
            if (s.length() > 1 && s.startsWith("0")) {
                return Integer.toString(Integer.parseUnsignedInt(s.substring(1), 8));
            }
            return Integer.toString(Integer.parseInt(s));
        } catch (NumberFormatException ignored) {
            return s;
        }
    }

    private static String parseLongLike(String raw) {
        String s = stripNumericSuffix(raw);
        try {
            if (s.startsWith("0x") || s.startsWith("0X")) {
                return Long.toString(Long.parseUnsignedLong(s.substring(2), 16));
            }
            if (s.startsWith("0b") || s.startsWith("0B")) {
                return Long.toString(Long.parseUnsignedLong(s.substring(2), 2));
            }
            if (s.length() > 1 && s.startsWith("0")) {
                return Long.toString(Long.parseUnsignedLong(s.substring(1), 8));
            }
            return Long.toString(Long.parseLong(s));
        } catch (NumberFormatException ignored) {
            return s;
        }
    }

    private static String stripNumericSuffix(String raw) {
        String s = raw.trim().replace("_", "");
        if (s.length() > 1) {
            char last = s.charAt(s.length() - 1);
            if (last == 'f' || last == 'F' || last == 'd' || last == 'D' || last == 'l' || last == 'L') {
                s = s.substring(0, s.length() - 1);
            }
        }
        // drop trailing .0 so int literals promoted to float/double (e.g. 2 vs 2.0f) match cleanly
        if (s.endsWith(".0")) {
            return s.substring(0, s.length() - 2);
        }
        return s;
    }
}
