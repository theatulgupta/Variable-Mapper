package com.mapper.core.matching.rules;

import com.mapper.core.matching.MappingRule;
import com.mapper.core.matching.MatchContext;
import com.mapper.core.matching.RuleResult;
import com.mapper.core.model.IrExpr;
import com.mapper.core.model.IrStmt;
import com.mapper.core.model.SourceExpr;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// matches unnamed IR expression temps to source expressions by substituting proven operand mappings
public class ExpressionRule implements MappingRule {

    private static final Pattern HEX_PATTERN = Pattern.compile("0[xX][0-9a-fA-F_]+[lL]?");
    private static final Pattern BIN_PATTERN = Pattern.compile("0[bB][01_]+[lL]?");
    private static final Pattern NUM_PATTERN = Pattern.compile("(?<![A-Za-z0-9_])(-?\\d+(?:\\.\\d+)?)([fFdDlL])?(?![A-Za-z0-9_])");
    private static final Pattern SOOT_CLASS_LITERAL = Pattern.compile("class\\s+\"L([^;\"]+);\"");
    private static final Set<String> COMMUTATIVE_OPS = Set.of("+", "*", "&", "|", "^");
    private static final Set<String> BINARY_OPS = Set.of("+", "-", "*", "/", "%", "&", "|", "^", "<<", ">>", ">>>");

    @Override
    public String name() {
        return "EXPRESSION_MATCH";
    }

    @Override
    public RuleResult tryMatch(MatchContext context) {
        if (context.line() <= 0) {
            return RuleResult.noMatch("no source line available");
        }

        String irName = context.irVariable().name();
        IrStmt defStmt = context.ir().statementsAt(context.line()).stream()
                .filter(st -> irName.equals(st.targetVar()) && st.expr() != null)
                .findFirst()
                .orElse(null);

        if (defStmt == null) {
            return RuleResult.noMatch("no structured IR expression defines variable at line " + context.line());
        }

        // replace literal values and already mapped variables so we can compare against source code
        IrExpr irExpr = defStmt.expr();
        List<String> resolved = new ArrayList<>(irExpr.operands().size());
        for (String operand : irExpr.operands()) {
            if (operand.startsWith("#")) {
                resolved.add(normalizeOperandForKey(operand.substring(1)));
            } else {
                String mapped = context.knownMappings().get(operand);
                if (mapped == null) {
                    // for 'new Type(args)', allow falling back to bare 'new Type' if unique on this line
                    if ("new".equals(irExpr.op()) && !irExpr.operands().isEmpty() && irExpr.operands().get(0).startsWith("#")) {
                        String bareKey = IrExpr.canonicalKey("new", List.of(irExpr.operands().get(0).substring(1)));
                        List<String> bareMatches = findMatchingTexts(context.source().expressionsAt(context.line()), bareKey);
                        if (bareMatches.size() == 1) {
                            return RuleResult.matched(bareMatches.get(0), "matched expression '" + bareMatches.get(0) + "' at line " + context.line());
                        }
                    }
                    return RuleResult.noMatch("operand '" + operand + "' not mapped yet");
                }
                resolved.add(normalizeOperandForKey(mapped));
            }
        }

        // match the normalized expression against source expressions at this line
        String key = IrExpr.canonicalKey(irExpr.op(), resolved);
        List<String> matches = findMatchingTexts(context.source().expressionsAt(context.line()), key);

        // for commutative math/bitwise ops, also try swapped operand order (e.g. 12 * n == n * 12)
        if (matches.isEmpty() && resolved.size() == 2 && COMMUTATIVE_OPS.contains(irExpr.op())) {
            String swappedKey = IrExpr.canonicalKey(irExpr.op(), List.of(resolved.get(1), resolved.get(0)));
            matches = findMatchingTexts(context.source().expressionsAt(context.line()), swappedKey);
        }

        // handle Jimple's signed constant form: 'x + -1' matches 'x - 1' and 'x - -1' matches 'x + 1'
        if (matches.isEmpty() && resolved.size() == 2 && ("+".equals(irExpr.op()) || "-".equals(irExpr.op()))) {
            String flippedKey = flipSignedOpKey(irExpr.op(), resolved.get(0), resolved.get(1));
            if (flippedKey != null) {
                matches = findMatchingTexts(context.source().expressionsAt(context.line()), flippedKey);
            }
        }

        // for arg-qualified 'new' expressions that didn't match exactly, retry without hidden inner-class 'this' arg
        if (matches.isEmpty() && "new".equals(irExpr.op()) && resolved.size() >= 2 && "this".equals(resolved.get(1))) {
            List<String> withoutThis = new ArrayList<>(resolved.size() - 1);
            withoutThis.add(resolved.get(0));
            withoutThis.addAll(resolved.subList(2, resolved.size()));
            String noThisKey = IrExpr.canonicalKey("new", withoutThis);
            matches = findMatchingTexts(context.source().expressionsAt(context.line()), noThisKey);
        }

        // for arg-qualified 'new' expressions that didn't match exactly, fall back to bare type name (exact line only)
        if (matches.isEmpty() && "new".equals(irExpr.op()) && resolved.size() > 1) {
            String bareNewKey = IrExpr.canonicalKey("new", List.of(resolved.get(0)));
            matches = findMatchingTexts(context.source().expressionsAt(context.line()), bareNewKey);
        }

        // fall back to expressions inside a multi-line statement (or enclosing multi-line expression) covering this line
        if (matches.isEmpty()) {
            List<SourceExpr> spanExprs = new ArrayList<>();
            for (var stmt : context.source().statementsAt(context.line())) {
                if (stmt.endLine() > stmt.startLine()) {
                    spanExprs.addAll(context.source().expressionsInRange(stmt.startLine(), stmt.endLine()));
                }
            }
            // also cover multi-line void calls like record(a\n - (b - c)); that have no assignment statement
            if (spanExprs.isEmpty()) {
                int minStart = context.line();
                int maxEnd = context.line();
                for (SourceExpr expr : context.source().multiLineExpressions()) {
                    if (expr.startLine() <= context.line()
                            && expr.endLine() >= context.line()) {
                        minStart = Math.min(minStart, expr.startLine());
                        maxEnd = Math.max(maxEnd, expr.endLine());
                    }
                }
                if (maxEnd > minStart) {
                    spanExprs.addAll(context.source().expressionsInRange(minStart, maxEnd));
                }
            }
            if (!spanExprs.isEmpty()) {
                matches = findMatchingTexts(spanExprs, key);
                if (matches.isEmpty() && "new".equals(irExpr.op()) && resolved.size() >= 2 && "this".equals(resolved.get(1))) {
                    List<String> withoutThis = new ArrayList<>(resolved.size() - 1);
                    withoutThis.add(resolved.get(0));
                    withoutThis.addAll(resolved.subList(2, resolved.size()));
                    matches = findMatchingTexts(spanExprs, IrExpr.canonicalKey("new", withoutThis));
                }
                if (matches.isEmpty() && resolved.size() == 2 && COMMUTATIVE_OPS.contains(irExpr.op())) {
                    String swappedKey = IrExpr.canonicalKey(irExpr.op(), List.of(resolved.get(1), resolved.get(0)));
                    matches = findMatchingTexts(spanExprs, swappedKey);
                }
                if (matches.isEmpty() && resolved.size() == 2 && ("+".equals(irExpr.op()) || "-".equals(irExpr.op()))) {
                    String flippedKey = flipSignedOpKey(irExpr.op(), resolved.get(0), resolved.get(1));
                    if (flippedKey != null) {
                        matches = findMatchingTexts(spanExprs, flippedKey);
                    }
                }
                // only accept bare 'new Type' across a multi-line span when it is unique (avoids 15-way array-init ties)
                if (matches.isEmpty() && "new".equals(irExpr.op()) && resolved.size() > 1) {
                    String bareNewKey = IrExpr.canonicalKey("new", List.of(resolved.get(0)));
                    List<String> bareSpanMatches = findMatchingTexts(spanExprs, bareNewKey);
                    if (bareSpanMatches.size() == 1) {
                        matches = bareSpanMatches;
                    }
                }
            }
        }

        if (matches.size() == 1) {
            return RuleResult.matched(matches.get(0), "matched expression '" + matches.get(0) + "' at line " + context.line());
        }
        if (matches.size() > 1) {
            // disambiguate shadowed this.field vs super.field reads using the IR field's declaring class
            if ("fget".equals(irExpr.op()) && defStmt.ownerClass() != null) {
                String currentClass = context.ir().methodKey().className();
                boolean isCurrentClass = defStmt.ownerClass().equals(currentClass);
                List<String> superMatches = matches.stream()
                        .filter(m -> m.startsWith("super.") || m.contains(".super."))
                        .toList();
                List<String> thisMatches = matches.stream()
                        .filter(m -> !m.startsWith("super.") && !m.contains(".super."))
                        .toList();
                if (isCurrentClass && thisMatches.size() == 1 && !superMatches.isEmpty()) {
                    return RuleResult.matched(thisMatches.get(0),
                            "matched current-class field '" + thisMatches.get(0) + "' at line " + context.line());
                }
                if (!isCurrentClass && superMatches.size() == 1 && !thisMatches.isEmpty()) {
                    return RuleResult.matched(superMatches.get(0),
                            "matched superclass field '" + superMatches.get(0) + "' at line " + context.line());
                }
            }
            // disambiguate Interface.super.method(...) vs super.method(...) using the IR call's declaring class
            if ("call".equals(irExpr.op()) && defStmt.ownerClass() != null) {
                String ownerSimple = simpleClassName(defStmt.ownerClass());
                List<String> qualifiedMatches = matches.stream()
                        .filter(m -> m.startsWith(ownerSimple + ".super."))
                        .toList();
                if (qualifiedMatches.size() == 1) {
                    return RuleResult.matched(qualifiedMatches.get(0),
                            "matched qualified super call '" + qualifiedMatches.get(0) + "' at line " + context.line());
                }
                List<String> plainSuperMatches = matches.stream()
                        .filter(m -> m.startsWith("super."))
                        .toList();
                List<String> otherQualified = matches.stream()
                        .filter(m -> m.contains(".super.") && !m.startsWith(ownerSimple + ".super."))
                        .toList();
                if (plainSuperMatches.size() == 1 && !otherQualified.isEmpty()) {
                    return RuleResult.matched(plainSuperMatches.get(0),
                            "matched super call '" + plainSuperMatches.get(0) + "' at line " + context.line());
                }
            }
            return RuleResult.ambiguous(matches, "multiple source expressions match '" + key + "' at line " + context.line());
        }

        // unique same-line binary shape fallback when an earlier temp expanded to an expression instead of a variable
        if (matches.isEmpty() && resolved.size() == 2 && BINARY_OPS.contains(irExpr.op())) {
            List<String> shapeMatches = findUniqueBinaryConstantMatches(
                    context.source().expressionsAt(context.line()), irExpr.op(), resolved.get(0), resolved.get(1));
            if (shapeMatches.size() == 1) {
                return RuleResult.matched(shapeMatches.get(0),
                        "matched unique '" + irExpr.op() + "' expression '" + shapeMatches.get(0) + "' at line " + context.line());
            }
        }

        return RuleResult.noMatch("no source expression matches '" + key + "' at line " + context.line());
    }

    private static List<String> findUniqueBinaryConstantMatches(List<SourceExpr> candidates, String op, String left, String right) {
        boolean leftConst = isNumericLiteral(left);
        boolean rightConst = isNumericLiteral(right);
        if (leftConst == rightConst) {
            return List.of();
        }
        String prefix = op + ":";
        List<String> matched = new ArrayList<>();
        for (SourceExpr expr : candidates) {
            String exprKey = expr.key();
            if (!exprKey.startsWith(prefix)) {
                continue;
            }
            String rest = exprKey.substring(prefix.length());
            int comma = rest.indexOf(',');
            if (comma <= 0 || rest.indexOf(',', comma + 1) >= 0) {
                continue;
            }
            String candLeft = rest.substring(0, comma);
            String candRight = rest.substring(comma + 1);
            boolean posMatch = (leftConst && left.equals(candLeft) && !isNumericLiteral(candRight))
                    || (rightConst && right.equals(candRight) && !isNumericLiteral(candLeft));
            if (posMatch && !matched.contains(expr.text())) {
                matched.add(expr.text());
            }
        }
        return matched;
    }

    private static String simpleClassName(String fqn) {
        int dot = fqn.lastIndexOf('.');
        String s = dot >= 0 ? fqn.substring(dot + 1) : fqn;
        int dollar = s.lastIndexOf('$');
        return dollar >= 0 ? s.substring(dollar + 1) : s;
    }

    private static boolean isNumericLiteral(String token) {
        return token != null && NUM_PATTERN.matcher(token).matches();
    }

    private static String flipSignedOpKey(String op, String left, String right) {
        if (right.startsWith("-") && right.length() > 1 && Character.isDigit(right.charAt(1))) {
            String flippedOp = "+".equals(op) ? "-" : "+";
            return IrExpr.canonicalKey(flippedOp, List.of(left, right.substring(1)));
        }
        return null;
    }

    private static List<String> findMatchingTexts(List<SourceExpr> candidates, String key) {
        return candidates.stream()
                .filter(expr -> expr.key().equals(key))
                .map(SourceExpr::text)
                .distinct()
                .sorted()
                .toList();
    }

    // normalizes literal differences (2.0 vs 2, 0.002f vs 0.002, 0xFF vs 255, "str" vs str) for key matching only
    private static String normalizeOperandForKey(String raw) {
        String s = raw.trim();
        // normalize Soot class literals like class "Lorg/sunflow/SunflowAPI;" to "SunflowAPI.class"
        Matcher cls = SOOT_CLASS_LITERAL.matcher(s);
        if (cls.matches()) {
            String fqn = cls.group(1);
            int slash = fqn.lastIndexOf('/');
            String simple = slash >= 0 ? fqn.substring(slash + 1) : fqn;
            int dollar = simple.lastIndexOf('$');
            if (dollar >= 0) {
                simple = simple.substring(dollar + 1);
            }
            return simple + ".class";
        }
        // strip surrounding quotes emitted by Tai-e/Soot string literal holders
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            s = s.substring(1, s.length() - 1);
        }
        // normalize boolean literals to 1/0 to match bytecode representation across all 3 frameworks
        if ("true".equals(s)) {
            return "1";
        }
        if ("false".equals(s)) {
            return "0";
        }
        // convert standalone or embedded hex literals like 0xFF or 0x00001 to decimal
        if (s.contains("0x") || s.contains("0X")) {
            Matcher m = HEX_PATTERN.matcher(s);
            StringBuilder sb = new StringBuilder();
            while (m.find()) {
                String tok = m.group().replace("_", "");
                boolean isLong = tok.endsWith("l") || tok.endsWith("L");
                String digits = isLong ? tok.substring(2, tok.length() - 1) : tok.substring(2);
                try {
                    String dec = isLong
                            ? Long.toString(Long.parseUnsignedLong(digits, 16))
                            : Integer.toString(Integer.parseUnsignedInt(digits, 16));
                    m.appendReplacement(sb, dec);
                } catch (NumberFormatException ignored) {
                    m.appendReplacement(sb, m.group());
                }
            }
            m.appendTail(sb);
            s = sb.toString();
        }
        // convert standalone or embedded binary literals like 0b1111 to decimal
        if (s.contains("0b") || s.contains("0B")) {
            Matcher m = BIN_PATTERN.matcher(s);
            StringBuilder sb = new StringBuilder();
            while (m.find()) {
                String tok = m.group().replace("_", "");
                boolean isLong = tok.endsWith("l") || tok.endsWith("L");
                String digits = isLong ? tok.substring(2, tok.length() - 1) : tok.substring(2);
                try {
                    String dec = isLong
                            ? Long.toString(Long.parseUnsignedLong(digits, 2))
                            : Integer.toString(Integer.parseUnsignedInt(digits, 2));
                    m.appendReplacement(sb, dec);
                } catch (NumberFormatException ignored) {
                    m.appendReplacement(sb, m.group());
                }
            }
            m.appendTail(sb);
            s = sb.toString();
        }
        // strip float/double/long suffixes and trailing .0 on numeric tokens (e.g. 2.0f -> 2, 0.002f -> 0.002)
        Matcher num = NUM_PATTERN.matcher(s);
        StringBuilder out = new StringBuilder();
        while (num.find()) {
            String base = num.group(1);
            if (base.endsWith(".0")) {
                base = base.substring(0, base.length() - 2);
            }
            num.appendReplacement(out, Matcher.quoteReplacement(base));
        }
        num.appendTail(out);
        return out.toString();
    }
}
