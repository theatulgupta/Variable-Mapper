package com.mapper.core.matching;

import com.mapper.core.model.IrMethod;
import com.mapper.core.model.IrStmt;
import com.mapper.core.model.IrVariable;
import com.mapper.core.model.SourceExpr;
import com.mapper.core.model.SourceMethod;
import com.mapper.core.model.SourceVariable;
import com.mapper.core.model.UnresolvedEntry;
import com.mapper.core.model.VariableKind;
import com.mapper.core.util.TypeNames;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// enforces strict deterministic soundness gates on LLM suggestions in both hybrid and full-llm modes
public final class LlmSanityChecker {

    private static final Pattern IDENTIFIER_PATTERN = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*");
    private static final Pattern INLINE_ARRAY_HEAD_PATTERN = Pattern.compile("new\\s+[\\w$.<>?\\[\\]\\s]+\\]\\s*\\{");
    private static final Pattern PRIMITIVE_CLASS_LITERAL_PATTERN = Pattern.compile("(?:boolean|byte|short|char|int|long|float|double|void)\\s*\\.\\s*class");
    private static final Pattern CAST_NO_SPACE_PATTERN = Pattern.compile("\\(([A-Za-z0-9_$.<>\\[\\]]+)\\)(?=[^\\s)])");

    private static final Set<String> JAVA_KEYWORDS_AND_LITERALS = Set.of(
            "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class",
            "const", "continue", "default", "do", "double", "else", "enum", "extends", "final",
            "finally", "float", "for", "goto", "if", "implements", "import", "instanceof", "int",
            "interface", "long", "native", "new", "package", "private", "protected", "public",
            "return", "short", "static", "strictfp", "super", "switch", "synchronized", "this",
            "throw", "throws", "transient", "try", "void", "volatile", "while", "yield", "var",
            "true", "false", "null"
    );

    private LlmSanityChecker() {
    }

    public record ValidationResult(boolean valid, String normalizedTarget, String rejectionReason) {
        public static ValidationResult ok(String normalizedTarget) {
            return new ValidationResult(true, normalizedTarget, null);
        }

        public static ValidationResult reject(String reason) {
            return new ValidationResult(false, null, reason);
        }
    }

    // validates a bounded hybrid pick against the variable's candidate list and locked deterministic mappings
    public static ValidationResult validateHybridPick(
            String irVariable,
            String chosenCandidate,
            double confidence,
            double minConfidence,
            Map<String, UnresolvedEntry> ambiguousByIrVar,
            Map<String, String> lockedDeterministic
    ) {
        if (irVariable == null || irVariable.isBlank()) {
            return ValidationResult.reject("missing irVariable name");
        }
        if (lockedDeterministic.containsKey(irVariable)) {
            return ValidationResult.reject("cannot overwrite already-locked deterministic variable '" + irVariable + "'");
        }
        UnresolvedEntry amb = ambiguousByIrVar.get(irVariable);
        if (amb == null) {
            return ValidationResult.reject("irVariable '" + irVariable + "' is not in the target unresolved set");
        }
        if (chosenCandidate == null || chosenCandidate.isBlank() || "UNRESOLVED".equalsIgnoreCase(chosenCandidate.trim())) {
            return ValidationResult.reject("LLM abstained (UNRESOLVED)");
        }
        String trimmed = stripWrappingBackticks(chosenCandidate.trim());
        if (confidence < minConfidence) {
            return ValidationResult.reject("confidence " + confidence + " below threshold " + minConfidence);
        }
        if (!amb.candidates().isEmpty() && !amb.candidates().contains(trimmed)) {
            return ValidationResult.reject("chosenCandidate '" + trimmed + "' is not in allowed candidate list " + amb.candidates());
        }
        Optional<String> purityError = checkOutputPurity(irVariable, trimmed);
        return purityError.map(ValidationResult::reject).orElseGet(() -> ValidationResult.ok(trimmed));
    }

    // validates a bounded hybrid pick with an additional IR-vs-source type compatibility guard
    public static ValidationResult validateHybridPick(
            SourceMethod sourceMethod,
            IrMethod irMethod,
            String irVariable,
            String chosenCandidate,
            double confidence,
            double minConfidence,
            Map<String, UnresolvedEntry> ambiguousByIrVar,
            Map<String, String> lockedDeterministic
    ) {
        ValidationResult base = validateHybridPick(
                irVariable, chosenCandidate, confidence, minConfidence, ambiguousByIrVar, lockedDeterministic
        );
        if (!base.valid()) {
            return base;
        }
        String candidate = base.normalizedTarget();
        IrVariable irVar = findIrVariable(irMethod, irVariable);
        int line = ambiguousByIrVar.get(irVariable).line();
        if (irVar != null && irVar.type() != null && !irVar.type().isBlank()) {
            var scoped = sourceMethod.findByNameInScope(candidate, line);
            if (!scoped.isEmpty()) {
                boolean compatible = scoped.stream().anyMatch(sv -> areTypesCompatible(irVar.type(), sv.type()));
                if (!compatible) {
                    return ValidationResult.reject("type mismatch between IR '" + irVar.type()
                            + "' and source candidate '" + candidate + ": " + scoped.get(0).type() + "'");
                }
            }
        }
        return base;
    }

    // validates an expression proposed in hybrid mode when no listed LHS candidate name fits the IR variable
    public static ValidationResult validateHybridExpression(
            SourceMethod sourceMethod,
            IrMethod irMethod,
            Set<String> snippetTokens,
            String irVariable,
            String proposedExpr,
            double confidence,
            double minConfidence,
            Map<String, UnresolvedEntry> ambiguousByIrVar,
            Map<String, String> lockedDeterministic
    ) {
        if (irVariable == null || irVariable.isBlank()) {
            return ValidationResult.reject("missing irVariable name");
        }
        if (lockedDeterministic.containsKey(irVariable)) {
            return ValidationResult.reject("cannot overwrite already-locked deterministic variable '" + irVariable + "'");
        }
        UnresolvedEntry amb = ambiguousByIrVar.get(irVariable);
        if (amb == null) {
            return ValidationResult.reject("irVariable '" + irVariable + "' is not in the target unresolved set");
        }
        if (proposedExpr == null || proposedExpr.isBlank() || "UNRESOLVED".equalsIgnoreCase(proposedExpr.trim())) {
            return ValidationResult.reject("LLM abstained (UNRESOLVED)");
        }
        String trimmed = canonicalizeTarget(sourceMethod, proposedExpr, amb.line());
        if (confidence < minConfidence) {
            return ValidationResult.reject("confidence " + confidence + " below threshold " + minConfidence);
        }
        Optional<String> purityError = checkOutputPurity(irVariable, trimmed);
        if (purityError.isPresent()) {
            return ValidationResult.reject(purityError.get());
        }
        if (!hasAtLeastOneSourceIdentifier(trimmed)) {
            return ValidationResult.reject("expression '" + trimmed + "' is a bare literal without any Java source identifier");
        }
        if (containsLeakedIrTempName(sourceMethod, irMethod, snippetTokens, trimmed)) {
            return ValidationResult.reject("expression '" + trimmed + "' leaks an internal IR temporary name");
        }
        if (!isLexicallyGrounded(sourceMethod, irMethod, snippetTokens, trimmed)) {
            return ValidationResult.reject("hallucinated or IR-only token in expression '" + trimmed + "' not present in method source");
        }
        IrVariable irVar = findIrVariable(irMethod, irVariable);
        Optional<String> typeError = checkExpressionTypeCompatibility(sourceMethod, irVar, trimmed, amb.line());
        if (typeError.isPresent()) {
            return ValidationResult.reject(typeError.get());
        }
        return ValidationResult.ok(trimmed);
    }

    // validates an open-ended full-LLM mapping proposal against the method's IR, line span, type, and source tokens
    public static ValidationResult validateFullProposal(
            SourceMethod sourceMethod,
            IrMethod irMethod,
            Set<String> snippetTokens,
            String irVariable,
            String proposedSource,
            int line,
            double confidence,
            double minConfidence,
            Set<String> alreadyAssignedIrVars
    ) {
        if (irVariable == null || irVariable.isBlank()) {
            return ValidationResult.reject("empty irVariable");
        }
        String irTrim = irVariable.trim();
        if (alreadyAssignedIrVars.contains(irTrim)) {
            return ValidationResult.reject("duplicate mapping proposal for irVariable '" + irTrim + "'");
        }
        IrVariable irVar = findIrVariable(irMethod, irTrim);
        if (irVar == null) {
            return ValidationResult.reject("irVariable '" + irTrim + "' does not exist in IrMethod");
        }
        if (proposedSource == null || proposedSource.isBlank()) {
            return ValidationResult.reject("empty srcVariable proposal");
        }
        String srcTrim = canonicalizeTarget(sourceMethod, proposedSource, line);
        if (confidence < minConfidence) {
            return ValidationResult.reject("confidence " + confidence + " below threshold " + minConfidence);
        }
        Optional<String> purityError = checkOutputPurity(irTrim, srcTrim);
        if (purityError.isPresent()) {
            return ValidationResult.reject(purityError.get());
        }
        if (!hasAtLeastOneSourceIdentifier(srcTrim)) {
            return ValidationResult.reject("srcVariable '" + srcTrim + "' is a bare literal without any Java source identifier");
        }
        int start = sourceMethod.startLine();
        int end = sourceMethod.endLine() > start ? sourceMethod.endLine() : Integer.MAX_VALUE;
        if (line > 0 && start > 0 && (line < start || line > end)) {
            return ValidationResult.reject("line " + line + " outside method span [" + start + ", " + end + "]");
        }
        if (containsLeakedIrTempName(sourceMethod, irMethod, snippetTokens, srcTrim)) {
            return ValidationResult.reject("srcVariable '" + srcTrim + "' leaks an internal IR temporary name");
        }
        if (!isLexicallyGrounded(sourceMethod, irMethod, snippetTokens, srcTrim)) {
            return ValidationResult.reject("hallucinated source token in '" + srcTrim + "' not present in method source");
        }
        Optional<String> typeError = checkExpressionTypeCompatibility(sourceMethod, irVar, srcTrim, line);
        if (typeError.isPresent()) {
            return ValidationResult.reject(typeError.get());
        }
        return ValidationResult.ok(srcTrim);
    }

    // normalizes LLM expression syntax to match SourceExprExtractor formatting exactly
    public static String canonicalizeTarget(SourceMethod sourceMethod, String rawTarget, int line) {
        String s = stripWrappingBackticks(rawTarget.trim());
        s = stripOuterParentheses(s);
        // normalize ~(-x) -> ~-x to match SourceExprExtractor display output
        if (s.startsWith("~(") && s.endsWith(")")) {
            s = "~" + stripOuterParentheses(s.substring(1));
        }
        // ensure a single space after cast parentheses: (int)x -> (int) x
        s = CAST_NO_SPACE_PATTERN.matcher(s).replaceAll("($1) ");
        s = canonicalizeThisField(sourceMethod, s, line);
        // snap to an exact SourceExpr on the same line when whitespace is the only difference
        String squashed = s.replaceAll("\\s+", "");
        for (SourceExpr expr : sourceMethod.expressionsAt(line)) {
            if (expr.text().replaceAll("\\s+", "").equals(squashed)) {
                return expr.text();
            }
        }
        return s;
    }

    private static String stripOuterParentheses(String s) {
        String cur = s.trim();
        while (cur.length() >= 2 && cur.startsWith("(") && cur.endsWith(")") && outerParensWrapWholeString(cur)) {
            cur = cur.substring(1, cur.length() - 1).trim();
        }
        return cur;
    }

    private static boolean outerParensWrapWholeString(String s) {
        int depth = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0 && i < s.length() - 1) {
                    return false;
                }
            }
        }
        return depth == 0;
    }

    // strips redundant 'this.' when no local, parameter, or super field with the same name exists in scope
    private static String canonicalizeThisField(SourceMethod sourceMethod, String target, int line) {
        if (!target.startsWith("this.") || target.length() <= 5) {
            return target;
        }
        String bare = target.substring(5);
        if (!IDENTIFIER_PATTERN.matcher(bare).matches()) {
            return target;
        }
        boolean shadowedByLocalOrParam = sourceMethod.findByNameInScope(bare, line).stream()
                .anyMatch(v -> v.kind() == VariableKind.LOCAL || v.kind() == VariableKind.PARAM);
        boolean mentionsSuperField = sourceMethod.expressions().stream()
                .anyMatch(e -> e.text() != null && e.text().contains("super." + bare));
        return (!shadowedByLocalOrParam && !mentionsSuperField) ? bare : target;
    }

    // checks whether an LLM 'SYNTHETIC' classification falsely hides a real source parameter, 'this', or named local
    public static Optional<String> validateFullSyntheticClaim(SourceMethod sourceMethod, IrMethod irMethod, IrVariable irVar, int line) {
        if (irVar.kind() == VariableKind.THIS && sourceMethod.findThis().isPresent()) {
            return Optional.of("receiver variable '" + irVar.name() + "' corresponds to 'this' and cannot be marked SYNTHETIC");
        }
        if (irVar.kind() == VariableKind.PARAM && irVar.paramIndex() >= 0) {
            Optional<SourceVariable> param = sourceMethod.findParam(irVar.paramIndex());
            if (param.isPresent() && !param.get().name().startsWith("this$") && !param.get().name().startsWith("val$")) {
                return Optional.of("formal parameter '" + irVar.name() + "' corresponds to source parameter '"
                        + param.get().name() + "' and must be MAPPED, not SYNTHETIC");
            }
        }
        if (irVar.debugName() != null && !irVar.debugName().isBlank()
                && !irVar.debugName().startsWith("this$") && !irVar.debugName().startsWith("val$")) {
            List<SourceVariable> scoped = sourceMethod.findByNameInScope(irVar.debugName(), line);
            if (!scoped.isEmpty()) {
                return Optional.of("IR variable '" + irVar.name() + "' has in-scope source debug name '"
                        + irVar.debugName() + "' and must be MAPPED, not SYNTHETIC");
            }
        }
        return Optional.empty();
    }

    // enforces framework-blind output purity invariants (no compiler captures, no statements/declarations)
    public static Optional<String> checkOutputPurity(String irVariable, String srcVariable) {
        if (irVariable.startsWith("this$") || irVariable.startsWith("val$")
                || srcVariable.startsWith("this$") || srcVariable.startsWith("val$")) {
            return Optional.of("synthetic outer/capture variable (this$/val$) cannot be published");
        }
        if (srcVariable.startsWith("#")) {
            return Optional.of("internal literal token '" + srcVariable + "' cannot be a source target");
        }
        // allow balanced braces inside inline array creation expressions like 'new int[][] { { 1, 2 }, { 3, 4 } }'
        String withoutInlineArrays = replaceInlineArrayLiterals(srcVariable);
        if (withoutInlineArrays.contains(";") || withoutInlineArrays.contains("{") || withoutInlineArrays.contains("}")
                || srcVariable.startsWith("public ") || srcVariable.startsWith("private ")
                || srcVariable.startsWith("protected ") || srcVariable.startsWith("class ")
                || srcVariable.startsWith("void ") || srcVariable.startsWith("return ")) {
            return Optional.of("srcVariable '" + srcVariable + "' is a statement or declaration, not a variable/expression");
        }
        return Optional.empty();
    }

    private static Optional<String> checkExpressionTypeCompatibility(
            SourceMethod sourceMethod,
            IrVariable irVar,
            String target,
            int line
    ) {
        if (irVar == null || irVar.type() == null || irVar.type().isBlank()) {
            return Optional.empty();
        }
        String irType = irVar.type();
        // if target is a single identifier matching an in-scope variable, check variable type compatibility
        if (IDENTIFIER_PATTERN.matcher(target).matches()) {
            if ("this".equals(target)) {
                return isPrimitive(irType)
                        ? Optional.of("type mismatch: 'this' cannot map to primitive IR variable of type '" + irType + "'")
                        : Optional.empty();
            }
            List<SourceVariable> scoped = sourceMethod.findByNameInScope(target, line);
            if (!scoped.isEmpty()) {
                boolean compatible = scoped.stream().anyMatch(sv -> areTypesCompatible(irType, sv.type()));
                if (!compatible) {
                    return Optional.of("type mismatch between IR '" + irType
                            + "' and source variable '" + target + ": " + scoped.get(0).type() + "'");
                }
            }
            return Optional.empty();
        }
        // if target is a boolean expression (instanceof or comparison), IR type cannot be an object/array reference
        boolean isBooleanExpr = target.contains(" instanceof ")
                || target.contains(" == ") || target.contains(" != ")
                || target.contains(" <= ") || target.contains(" >= ")
                || target.contains(" && ") || target.contains(" || ")
                || target.startsWith("!");
        if (isBooleanExpr && !isPrimitive(irType) && !"java.lang.Boolean".equals(irType)) {
            return Optional.of("type mismatch: boolean expression '" + target
                    + "' cannot map to reference IR type '" + irType + "'");
        }
        // if target is an object allocation 'new Foo(...)' (not an array), IR type cannot be primitive
        if (target.startsWith("new ") && !target.contains("[") && isPrimitive(irType)) {
            return Optional.of("type mismatch: object allocation '" + target
                    + "' cannot map to primitive IR type '" + irType + "'");
        }
        return Optional.empty();
    }

    private static boolean hasAtLeastOneSourceIdentifier(String expr) {
        if ("new_array".equals(replaceInlineArrayLiterals(expr.trim()))
                || PRIMITIVE_CLASS_LITERAL_PATTERN.matcher(expr).matches()) {
            return true;
        }
        String withoutStrings = expr.replaceAll("\"([^\"\\\\]|\\\\.)*\"", "\"\"")
                .replaceAll("'([^'\\\\]|\\\\.)*'", "''");
        Matcher m = IDENTIFIER_PATTERN.matcher(withoutStrings);
        while (m.find()) {
            String tok = m.group();
            if ("this".equals(tok) || !JAVA_KEYWORDS_AND_LITERALS.contains(tok)) {
                return true;
            }
        }
        return false;
    }

    // replaces 1D or nested multi-dimensional inline array initializers with 'new_array' when free of semicolons
    private static String replaceInlineArrayLiterals(String expr) {
        Matcher m = INLINE_ARRAY_HEAD_PATTERN.matcher(expr);
        if (!m.find()) {
            return expr;
        }
        StringBuilder out = new StringBuilder();
        int cursor = 0;
        do {
            int openBrace = m.end() - 1;
            int closeBrace = findMatchingBraceWithoutSemicolon(expr, openBrace);
            if (closeBrace < 0) {
                continue;
            }
            out.append(expr, cursor, m.start()).append("new_array");
            cursor = closeBrace + 1;
            m.region(cursor, expr.length());
        } while (m.find());
        out.append(expr, cursor, expr.length());
        return out.toString();
    }

    // scans balanced curly braces while skipping string/char literals and rejecting semicolons inside
    private static int findMatchingBraceWithoutSemicolon(String s, int openBrace) {
        int depth = 0;
        for (int i = openBrace; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\'') {
                i = skipQuotedLiteral(s, i, c);
                if (i < 0) {
                    return -1;
                }
            } else if (c == ';') {
                return -1;
            } else if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static int skipQuotedLiteral(String s, int start, char quote) {
        for (int i = start + 1; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\') {
                i++;
            } else if (c == quote) {
                return i;
            }
        }
        return -1;
    }

    private static boolean containsLeakedIrTempName(
            SourceMethod sourceMethod,
            IrMethod irMethod,
            Set<String> snippetTokens,
            String proposedSource
    ) {
        Set<String> validSourceTokens = buildAllowedSourceTokens(sourceMethod, snippetTokens);
        Set<String> irOnlyTempNames = new HashSet<>();
        for (IrVariable iv : irMethod.variables()) {
            if (!validSourceTokens.contains(iv.name())) {
                irOnlyTempNames.add(iv.name());
            }
        }
        if (irOnlyTempNames.isEmpty()) {
            return false;
        }
        String withoutStrings = proposedSource.replaceAll("\"([^\"\\\\]|\\\\.)*\"", "\"\"");
        Matcher m = IDENTIFIER_PATTERN.matcher(withoutStrings);
        while (m.find()) {
            if (irOnlyTempNames.contains(m.group())) {
                return true;
            }
        }
        return false;
    }

    // checks that every identifier in proposedSource actually appears in the method's AST or source text
    public static boolean isLexicallyGrounded(
            SourceMethod sourceMethod,
            Set<String> snippetTokens,
            String proposedSource
    ) {
        return isLexicallyGrounded(sourceMethod, null, snippetTokens, proposedSource);
    }

    // also allows real non-synthetic member names referenced by IR call/fget ops (e.g. record pattern accessors like inner())
    public static boolean isLexicallyGrounded(
            SourceMethod sourceMethod,
            IrMethod irMethod,
            Set<String> snippetTokens,
            String proposedSource
    ) {
        Set<String> allowedTokens = buildAllowedSourceTokens(sourceMethod, snippetTokens);
        if (irMethod != null) {
            for (IrStmt st : irMethod.statements()) {
                if (st.expr() == null) {
                    continue;
                }
                String op = st.expr().op();
                if (("call".equals(op) || "fget".equals(op)) && st.expr().operands().size() >= 2) {
                    String memberToken = st.expr().operands().get(1);
                    if (memberToken.startsWith("#") && memberToken.length() > 1 && !memberToken.contains("$")) {
                        String memberName = memberToken.substring(1);
                        if (IDENTIFIER_PATTERN.matcher(memberName).matches()) {
                            allowedTokens.add(memberName);
                        }
                    }
                }
            }
        }
        String withoutStrings = proposedSource.replaceAll("\"([^\"\\\\]|\\\\.)*\"", "\"\"")
                .replaceAll("'([^'\\\\]|\\\\.)*'", "''");
        Matcher m = IDENTIFIER_PATTERN.matcher(withoutStrings);
        while (m.find()) {
            String tok = m.group();
            if (JAVA_KEYWORDS_AND_LITERALS.contains(tok)) {
                continue;
            }
            if (!allowedTokens.contains(tok)) {
                return false;
            }
        }
        return true;
    }

    private static Set<String> buildAllowedSourceTokens(SourceMethod sourceMethod, Set<String> snippetTokens) {
        Set<String> allowedTokens = new HashSet<>(snippetTokens);
        for (SourceVariable v : sourceMethod.variables()) {
            allowedTokens.add(v.name());
            String simpleType = TypeNames.simpleName(v.type()).replace("[]", "");
            if (!simpleType.isEmpty()) {
                allowedTokens.add(simpleType);
            }
        }
        for (SourceExpr e : sourceMethod.expressions()) {
            extractIdentifiers(e.text(), allowedTokens);
        }
        return allowedTokens;
    }

    private static IrVariable findIrVariable(IrMethod irMethod, String name) {
        for (IrVariable v : irMethod.variables()) {
            if (v.name().equals(name)) {
                return v;
            }
        }
        return null;
    }

    private static String stripWrappingBackticks(String s) {
        if (s.length() >= 2 && s.startsWith("`") && s.endsWith("`")) {
            return s.substring(1, s.length() - 1).trim();
        }
        return s;
    }

    private static boolean areTypesCompatible(String irType, String srcType) {
        if (irType == null || irType.isBlank() || srcType == null || srcType.isBlank()) {
            return true;
        }
        boolean irPrim = isPrimitive(irType);
        boolean srcPrim = isPrimitive(srcType);
        if (irPrim != srcPrim) {
            return false;
        }
        if (irPrim) {
            if (irType.equals(srcType) || TypeNames.sameSimpleType(irType, srcType)) {
                return true;
            }
            // JVM bytecode widens boolean/byte/short/char locals to int on the operand stack
            return "int".equals(irType)
                    && ("boolean".equals(srcType) || "byte".equals(srcType) || "short".equals(srcType) || "char".equals(srcType));
        }
        return true;
    }

    private static boolean isPrimitive(String type) {
        return switch (type) {
            case "boolean", "byte", "short", "char", "int", "long", "float", "double" -> true;
            default -> false;
        };
    }

    public static Set<String> tokenizeIdentifiers(String text) {
        Set<String> tokens = new HashSet<>();
        extractIdentifiers(text, tokens);
        return tokens;
    }

    private static void extractIdentifiers(String text, Set<String> out) {
        if (text == null || text.isEmpty()) {
            return;
        }
        Matcher m = IDENTIFIER_PATTERN.matcher(text);
        while (m.find()) {
            out.add(m.group());
        }
    }
}
