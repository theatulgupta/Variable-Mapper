package com.mapper.source;

import com.github.javaparser.ast.Modifier;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.BooleanLiteralExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.CharLiteralExpr;
import com.github.javaparser.ast.expr.DoubleLiteralExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.IntegerLiteralExpr;
import com.github.javaparser.ast.expr.LongLiteralExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

// evaluates pure compile-time constant math expressions (e.g. 2 * Math.PI, 1024 * 1024) for IR key matching
final class ConstantExprEvaluator {

    private ConstantExprEvaluator() {
    }

    // collects compile-time constant static final fields from enclosing type declarations
    static Map<String, String> collectEnclosingConstants(Node node) {
        Map<String, String> constants = new LinkedHashMap<>();
        Node current = node;
        while (current != null) {
            if (current instanceof TypeDeclaration<?> td) {
                collectDeclaredConstants(td.getFields(), constants);
            }
            current = current.getParentNode().orElse(null);
        }
        return constants;
    }

    // collects compile-time constant static final fields declared directly on a class or interface
    static Map<String, String> collectDeclaredConstants(List<FieldDeclaration> fields) {
        Map<String, String> constants = new LinkedHashMap<>();
        collectDeclaredConstants(fields, constants);
        return constants;
    }

    private static void collectDeclaredConstants(List<FieldDeclaration> fields, Map<String, String> out) {
        for (FieldDeclaration field : fields) {
            // interface fields are implicitly public static final in Java
            boolean inInterface = field.getParentNode()
                    .map(p -> p instanceof ClassOrInterfaceDeclaration c && c.isInterface())
                    .orElse(false);
            boolean isStaticFinal = inInterface
                    || (field.getModifiers().contains(Modifier.staticModifier())
                        && field.getModifiers().contains(Modifier.finalModifier()));
            if (!isStaticFinal) {
                continue;
            }
            for (VariableDeclarator vd : field.getVariables()) {
                vd.getInitializer().ifPresent(init -> {
                    String val = evalLiteralOrConst(init, out);
                    if (val != null) {
                        out.putIfAbsent(vd.getNameAsString(), val);
                    }
                });
            }
        }
    }

    // collects unambiguous local 'final' variables initialized to compile-time constants (e.g. final int prime = 31)
    static Map<String, String> collectLocalConstants(Node root) {
        return collectLocalConstants(root, Map.of());
    }

    static Map<String, String> collectLocalConstants(Node root, Map<String, String> knownConsts) {
        Map<String, String> constants = new LinkedHashMap<>();
        Map<String, Integer> declCounts = new HashMap<>();
        Set<String> ambiguous = new HashSet<>();

        root.findAll(VariableDeclarationExpr.class).forEach(vde -> {
            for (VariableDeclarator vd : vde.getVariables()) {
                String name = vd.getNameAsString();
                int count = declCounts.merge(name, 1, (a, b) -> (a == null ? 0 : a) + (b == null ? 0 : b));
                if (count > 1) {
                    ambiguous.add(name);
                    constants.remove(name);
                    continue;
                }
                if (vde.isFinal()) {
                    vd.getInitializer().ifPresent(init -> {
                        String val = evalLiteralOrConst(init, knownConsts);
                        if (val != null) {
                            constants.put(name, val);
                        }
                    });
                }
            }
        });
        ambiguous.forEach(constants::remove);
        return constants;
    }

    private static String evalLiteralOrConst(Expression expr, Map<String, String> knownConsts) {
        while (expr.isEnclosedExpr()) {
            expr = expr.asEnclosedExpr().getInner();
        }
        if (expr instanceof StringLiteralExpr str) {
            return str.asString();
        }
        if (expr instanceof BooleanLiteralExpr bool) {
            return bool.getValue() ? "1" : "0";
        }
        if (expr instanceof CharLiteralExpr ch) {
            return String.valueOf((int) ch.asChar());
        }
        if (expr instanceof NameExpr ne && !knownConsts.isEmpty()) {
            return knownConsts.get(ne.getNameAsString());
        }
        String numeric = tryEval(expr, knownConsts);
        if (numeric != null) {
            return numeric;
        }
        // fold compile-time string concatenation constants like "L" + CLASS_NAME + ";"
        if (expr instanceof BinaryExpr bin && bin.getOperator() == BinaryExpr.Operator.PLUS) {
            return evalStringConcat(bin, knownConsts);
        }
        return null;
    }

    private static String evalStringConcat(Expression expr, Map<String, String> knownConsts) {
        while (expr.isEnclosedExpr()) {
            expr = expr.asEnclosedExpr().getInner();
        }
        if (expr instanceof StringLiteralExpr str) {
            return str.asString();
        }
        if (expr instanceof CharLiteralExpr ch) {
            return String.valueOf(ch.asChar());
        }
        if (expr instanceof NameExpr ne && !knownConsts.isEmpty()) {
            return knownConsts.get(ne.getNameAsString());
        }
        if (expr instanceof BinaryExpr bin && bin.getOperator() == BinaryExpr.Operator.PLUS) {
            String left = evalStringConcat(bin.getLeft(), knownConsts);
            String right = evalStringConcat(bin.getRight(), knownConsts);
            if (left != null && right != null) {
                return left + right;
            }
        }
        return null;
    }

    static String tryEval(Expression expr) {
        return tryEval(expr, Map.of());
    }

    static String tryEval(Expression expr, Map<String, String> knownConsts) {
        while (expr.isEnclosedExpr()) {
            expr = expr.asEnclosedExpr().getInner();
        }
        // leave bare identifiers and non-Math field reads unfolded so keyOperand emits both raw and folded keys
        if (expr instanceof NameExpr) {
            return null;
        }
        if (expr instanceof FieldAccessExpr fa) {
            String scope = fa.getScope().toString().trim();
            if (!"Math".equals(scope) && !"java.lang.Math".equals(scope)) {
                return null;
            }
        }
        Number val = eval(expr, knownConsts);
        if (val == null) {
            return null;
        }
        if (val instanceof Integer i) {
            return Integer.toString(i);
        }
        if (val instanceof Long l) {
            return Long.toString(l);
        }
        if (val instanceof Float f) {
            if (!Float.isFinite(f)) {
                return null;
            }
            String s = Float.toString(f);
            return s.endsWith(".0") ? s.substring(0, s.length() - 2) : s;
        }
        double d = val.doubleValue();
        if (!Double.isFinite(d)) {
            return null;
        }
        String s = Double.toString(d);
        return s.endsWith(".0") ? s.substring(0, s.length() - 2) : s;
    }

    private static Number parseKnownConst(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String s = raw.trim();
        try {
            if (s.indexOf('.') >= 0 || s.indexOf('e') >= 0 || s.indexOf('E') >= 0) {
                return Double.parseDouble(s);
            }
            long l = Long.parseLong(s);
            if (l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE) {
                return (int) l;
            }
            return l;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static Number eval(Expression expr, Map<String, String> knownConsts) {
        while (expr.isEnclosedExpr()) {
            expr = expr.asEnclosedExpr().getInner();
        }
        if (expr instanceof IntegerLiteralExpr il) {
            return parseInt(il.getValue());
        }
        if (expr instanceof LongLiteralExpr ll) {
            return parseLong(ll.getValue());
        }
        if (expr instanceof CharLiteralExpr cl) {
            return (int) cl.asChar();
        }
        if (expr instanceof DoubleLiteralExpr dl) {
            String raw = dl.getValue().trim().replace("_", "");
            try {
                if (raw.endsWith("f") || raw.endsWith("F")) {
                    return Float.parseFloat(raw.substring(0, raw.length() - 1));
                }
                if (raw.endsWith("d") || raw.endsWith("D")) {
                    return Double.parseDouble(raw.substring(0, raw.length() - 1));
                }
                return Double.parseDouble(raw);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        if (expr instanceof NameExpr ne && !knownConsts.isEmpty()) {
            return parseKnownConst(knownConsts.get(ne.getNameAsString()));
        }
        if (expr instanceof FieldAccessExpr fa) {
            String scope = fa.getScope().toString().trim();
            if ("Math".equals(scope) || "java.lang.Math".equals(scope)) {
                if ("PI".equals(fa.getNameAsString())) {
                    return Math.PI;
                }
                if ("E".equals(fa.getNameAsString())) {
                    return Math.E;
                }
            }
            if (!knownConsts.isEmpty()) {
                return parseKnownConst(knownConsts.get(fa.getNameAsString()));
            }
            return null;
        }
        if (expr instanceof UnaryExpr un) {
            Number inner = eval(un.getExpression(), knownConsts);
            if (inner == null) {
                return null;
            }
            return switch (un.getOperator()) {
                case PLUS -> inner;
                case MINUS -> {
                    if (inner instanceof Integer i) yield -i;
                    if (inner instanceof Long l) yield -l;
                    if (inner instanceof Float f) yield -f;
                    yield -inner.doubleValue();
                }
                case BITWISE_COMPLEMENT -> {
                    if (inner instanceof Integer i) yield ~i;
                    if (inner instanceof Long l) yield ~l;
                    yield null;
                }
                default -> null;
            };
        }
        if (expr instanceof CastExpr cast) {
            Number inner = eval(cast.getExpression(), knownConsts);
            if (inner == null) {
                return null;
            }
            return switch (cast.getType().asString()) {
                case "float" -> inner.floatValue();
                case "double" -> inner.doubleValue();
                case "int" -> inner.intValue();
                case "long" -> inner.longValue();
                case "short" -> (int) inner.shortValue();
                case "byte" -> (int) inner.byteValue();
                case "char" -> (int) (char) inner.intValue();
                default -> null;
            };
        }
        if (expr instanceof BinaryExpr bin) {
            Number left = eval(bin.getLeft(), knownConsts);
            Number right = eval(bin.getRight(), knownConsts);
            if (left == null || right == null) {
                return null;
            }
            return applyBinary(bin.getOperator(), left, right);
        }
        return null;
    }

    private static Number applyBinary(BinaryExpr.Operator op, Number a, Number b) {
        boolean isDouble = a instanceof Double || b instanceof Double;
        boolean isFloat = !isDouble && (a instanceof Float || b instanceof Float);
        boolean isLong = !isDouble && !isFloat && (a instanceof Long || b instanceof Long);

        if (isDouble) {
            double x = a.doubleValue(), y = b.doubleValue();
            return switch (op) {
                case PLUS -> x + y;
                case MINUS -> x - y;
                case MULTIPLY -> x * y;
                case DIVIDE -> y == 0.0 ? null : x / y;
                case REMAINDER -> y == 0.0 ? null : x % y;
                default -> null;
            };
        }
        if (isFloat) {
            float x = a.floatValue(), y = b.floatValue();
            return switch (op) {
                case PLUS -> x + y;
                case MINUS -> x - y;
                case MULTIPLY -> x * y;
                case DIVIDE -> y == 0.0f ? null : x / y;
                case REMAINDER -> y == 0.0f ? null : x % y;
                default -> null;
            };
        }
        if (isLong) {
            long x = a.longValue(), y = b.longValue();
            return switch (op) {
                case PLUS -> x + y;
                case MINUS -> x - y;
                case MULTIPLY -> x * y;
                case DIVIDE -> y == 0L ? null : x / y;
                case REMAINDER -> y == 0L ? null : x % y;
                case BINARY_AND -> x & y;
                case BINARY_OR -> x | y;
                case XOR -> x ^ y;
                case LEFT_SHIFT -> x << y;
                case SIGNED_RIGHT_SHIFT -> x >> y;
                case UNSIGNED_RIGHT_SHIFT -> x >>> y;
                default -> null;
            };
        }
        int x = a.intValue(), y = b.intValue();
        return switch (op) {
            case PLUS -> x + y;
            case MINUS -> x - y;
            case MULTIPLY -> x * y;
            case DIVIDE -> y == 0 ? null : x / y;
            case REMAINDER -> y == 0 ? null : x % y;
            case BINARY_AND -> x & y;
            case BINARY_OR -> x | y;
            case XOR -> x ^ y;
            case LEFT_SHIFT -> x << y;
            case SIGNED_RIGHT_SHIFT -> x >> y;
            case UNSIGNED_RIGHT_SHIFT -> x >>> y;
            default -> null;
        };
    }

    private static Integer parseInt(String raw) {
        String s = raw.trim().replace("_", "");
        try {
            if (s.startsWith("0x") || s.startsWith("0X")) return Integer.parseUnsignedInt(s.substring(2), 16);
            if (s.startsWith("0b") || s.startsWith("0B")) return Integer.parseUnsignedInt(s.substring(2), 2);
            if (s.length() > 1 && s.startsWith("0")) return Integer.parseUnsignedInt(s.substring(1), 8);
            return Integer.parseInt(s);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static Long parseLong(String raw) {
        String s = raw.trim().replace("_", "");
        if (s.endsWith("l") || s.endsWith("L")) s = s.substring(0, s.length() - 1);
        try {
            if (s.startsWith("0x") || s.startsWith("0X")) return Long.parseUnsignedLong(s.substring(2), 16);
            if (s.startsWith("0b") || s.startsWith("0B")) return Long.parseUnsignedLong(s.substring(2), 2);
            if (s.length() > 1 && s.startsWith("0")) return Long.parseUnsignedLong(s.substring(1), 8);
            return Long.parseLong(s);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }
}
