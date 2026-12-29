package com.mapper.llm.hybrid;

import com.mapper.core.model.IrMethod;
import com.mapper.core.model.IrStmt;
import com.mapper.core.model.IrVariable;
import com.mapper.core.model.MappingEntry;
import com.mapper.core.model.SourceMethod;
import com.mapper.core.model.SourceVariable;
import com.mapper.core.model.UnresolvedEntry;
import com.mapper.core.util.PromptLoader;
import com.mapper.llm.shared.SourceSnippetReader;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;

// builds bounded hybrid disambiguation prompts supporting candidate picks AND grounded Java source expressions
public final class HybridPrompt {

    private static final String SYSTEM_TEMPLATE = PromptLoader.load(HybridPrompt.class, "/prompts/hybrid-system.txt");

    private HybridPrompt() {
    }

    // fills the framework ID and IR guide placeholders in the hybrid system prompt
    public static String systemPrompt(String frameworkId, String irPromptGuide) {
        return SYSTEM_TEMPLATE
                .replace("{{FRAMEWORK_ID}}", frameworkId)
                .replace("{{IR_PROMPT_GUIDE}}", irPromptGuide == null ? "" : irPromptGuide.trim())
                .trim();
    }

    // builds the disambiguation prompt with locked context, targets, candidates, and retry feedback
    public static String userPrompt(
            SourceMethod sourceMethod,
            IrMethod irMethod,
            List<MappingEntry> lockedMappings,
            List<UnresolvedEntry> targetAmbiguous,
            SourceSnippetReader snippetReader,
            int maxIrChars
    ) {
        Set<Integer> focusLines = new TreeSet<>();
        for (UnresolvedEntry u : targetAmbiguous) {
            if (u.line() > 0) {
                focusLines.add(u.line());
            }
        }

        StringBuilder sb = new StringBuilder();
        sb.append("### Method Signature\n");
        sb.append(sourceMethod.methodKey().signature()).append("\n\n");

        sb.append("### Line-Numbered Java Source\n```java\n");
        sb.append(snippetReader.readMethodSnippet(sourceMethod, focusLines));
        sb.append("```\n\n");

        sb.append("### Nearby Locked Deterministic Mappings (Ground-Truth Context — DO NOT CHANGE)\n");
        Set<String> relevantReads = new TreeSet<>();
        for (UnresolvedEntry u : targetAmbiguous) {
            for (IrStmt st : findDefiningStatements(irMethod, u.irVariable(), u.line())) {
                relevantReads.addAll(st.readVars());
            }
        }
        List<MappingEntry> nearbyLocked = lockedMappings.stream()
                .filter(m -> relevantReads.contains(m.irVariable())
                        || focusLines.isEmpty()
                        || focusLines.stream().anyMatch(f -> Math.abs(m.line() - f) <= 15))
                .toList();
        if (nearbyLocked.isEmpty()) {
            sb.append("(none)\n\n");
        } else {
            for (MappingEntry m : nearbyLocked) {
                sb.append("- `").append(m.irVariable()).append("` -> `").append(m.srcVariable())
                        .append("` (line ").append(m.line()).append(")\n");
            }
            sb.append("\n");
        }

        sb.append("### Target Ambiguous IR Variables to Resolve\n");
        for (UnresolvedEntry u : targetAmbiguous) {
            IrVariable irVar = findIrVar(irMethod, u.irVariable());
            String irType = (irVar == null || irVar.type() == null || irVar.type().isBlank()) ? "unknown" : irVar.type();
            String irKind = irVar == null ? "UNKNOWN" : irVar.kind().name();

            sb.append("- IR Variable: `").append(u.irVariable()).append("`")
                    .append(" (type: `").append(irType).append("`, kind: `").append(irKind)
                    .append("`, line ").append(u.line()).append(")\n");

            sb.append("  Allowed Candidates: ").append(u.candidates()).append("\n");
            sb.append("  Candidate Types: ").append(formatCandidatesWithTypes(sourceMethod, u)).append("\n");
            sb.append("  Deterministic Tie Reason: ").append(u.reason()).append("\n");

            List<IrStmt> definingStmts = findDefiningStatements(irMethod, u.irVariable(), u.line());
            if (!definingStmts.isEmpty()) {
                sb.append("  Defining IR Statement(s):\n");
                for (IrStmt st : definingStmts) {
                    sb.append("    L").append(st.line())
                            .append(": kind=").append(st.kind())
                            .append(", target=").append(st.targetVar())
                            .append(", reads=").append(st.readVars())
                            .append(st.fieldName() != null ? ", field=" + st.fieldName() : "")
                            .append(st.expr() != null ? ", expr=" + st.expr().op() + st.expr().operands() : "")
                            .append("\n");
                }
            }
        }
        sb.append("\n");

        sb.append("### Method IR\n```text\n");
        sb.append(formatIrForPrompt(irMethod, focusLines, maxIrChars));
        sb.append("\n```\n");

        return sb.toString();
    }

    private static IrVariable findIrVar(IrMethod irMethod, String name) {
        for (IrVariable v : irMethod.variables()) {
            if (v.name().equals(name)) {
                return v;
            }
        }
        return null;
    }

    // annotates each ambiguous candidate with its declared source type when available
    private static String formatCandidatesWithTypes(SourceMethod sourceMethod, UnresolvedEntry u) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < u.candidates().size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            String cand = u.candidates().get(i);
            List<SourceVariable> scoped = sourceMethod.findByNameInScope(cand, u.line());
            if (!scoped.isEmpty() && scoped.get(0).type() != null && !scoped.get(0).type().isBlank()) {
                sb.append(cand).append(": ").append(scoped.get(0).type());
            } else {
                sb.append(cand);
            }
        }
        return sb.toString();
    }

    public static List<IrStmt> findDefiningStatements(IrMethod irMethod, String irVarName, int line) {
        List<IrStmt> defs = irMethod.defsOf(irVarName);
        if (!defs.isEmpty()) {
            return defs.size() <= 4 ? defs : defs.subList(0, 4);
        }
        List<IrStmt> atLine = irMethod.statementsAt(line);
        return atLine.size() <= 4 ? atLine : atLine.subList(0, 4);
    }

    // keeps raw IR focused on target lines when a method exceeds the prompt character budget
    public static String formatIrForPrompt(IrMethod irMethod, Set<Integer> focusLines, int maxIrChars) {
        String raw = irMethod.rawIr() == null ? "" : irMethod.rawIr().trim();
        if (!raw.isEmpty() && raw.length() <= maxIrChars) {
            return raw;
        }
        // when rawIr is huge (e.g. H2 Parser), emit compact structured IR statements around focus lines
        StringBuilder sb = new StringBuilder();
        sb.append("// Compact structured IR statements (raw IR exceeded ").append(maxIrChars).append(" chars)\n");
        for (IrStmt st : irMethod.statements()) {
            boolean nearFocus = focusLines == null || focusLines.isEmpty()
                    || focusLines.stream().anyMatch(f -> Math.abs(st.line() - f) <= 15);
            if (nearFocus) {
                sb.append(String.format("L%d: %-11s target=%-10s reads=%s expr=%s%n",
                        st.line(),
                        st.kind(),
                        st.targetVar() == null ? "-" : st.targetVar(),
                        st.readVars(),
                        st.expr() == null ? "-" : st.expr().op() + st.expr().operands()));
            }
        }
        String compact = sb.toString();
        return compact.length() <= maxIrChars ? compact : compact.substring(0, maxIrChars) + "\n... [truncated]";
    }
}
