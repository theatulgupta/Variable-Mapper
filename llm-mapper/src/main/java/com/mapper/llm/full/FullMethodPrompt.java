package com.mapper.llm.full;

import com.mapper.core.model.IrMethod;
import com.mapper.core.model.IrStmt;
import com.mapper.core.model.IrVariable;
import com.mapper.core.model.SourceMethod;
import com.mapper.core.util.PromptLoader;
import com.mapper.llm.hybrid.HybridPrompt;
import com.mapper.llm.shared.SourceSnippetReader;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;

// builds prompts for pure end-to-end LLM variable mapping without deterministic rule hints
public final class FullMethodPrompt {

    private static final String SYSTEM_TEMPLATE = PromptLoader.load(FullMethodPrompt.class, "/prompts/llm-system.txt");

    private FullMethodPrompt() {
    }

    public static String systemPrompt(String frameworkId, String irPromptGuide) {
        return SYSTEM_TEMPLATE
                .replace("{{FRAMEWORK_ID}}", frameworkId)
                .replace("{{IR_PROMPT_GUIDE}}", irPromptGuide == null ? "" : irPromptGuide.trim())
                .trim();
    }

    public static String userPrompt(
            SourceMethod sourceMethod,
            IrMethod irMethod,
            SourceSnippetReader snippetReader,
            int maxIrChars
    ) {
        return userPrompt(sourceMethod, irMethod, irMethod.variables(), snippetReader, maxIrChars);
    }

    public static String userPrompt(
            SourceMethod sourceMethod,
            IrMethod irMethod,
            List<IrVariable> targetVars,
            SourceSnippetReader snippetReader,
            int maxIrChars
    ) {
        Set<Integer> focusLines = new TreeSet<>();
        for (IrVariable v : targetVars) {
            if (v.firstLine() > 0) {
                focusLines.add(v.firstLine());
            }
        }

        StringBuilder sb = new StringBuilder();
        sb.append("### Method Signature\n");
        sb.append(sourceMethod.methodKey().signature()).append("\n\n");

        sb.append("### Line-Numbered Java Source\n```java\n");
        sb.append(snippetReader.readMethodSnippet(sourceMethod, focusLines));
        sb.append("```\n\n");

        sb.append("### IR Variables to Classify (").append(targetVars.size()).append(" variables)\n");
        for (IrVariable v : targetVars) {
            int line = v.firstLine() > 0 ? v.firstLine() : sourceMethod.startLine();
            sb.append("- `").append(v.name()).append("` (type: `").append(v.type())
                    .append("`, kind: ").append(v.kind())
                    .append(v.paramIndex() >= 0 ? ", paramIndex: " + v.paramIndex() : "")
                    .append(", firstLine: ").append(line)
                    .append(")\n");
            List<IrStmt> defs = HybridPrompt.findDefiningStatements(irMethod, v.name(), line);
            for (IrStmt st : defs) {
                sb.append("    def L").append(st.line())
                        .append(": kind=").append(st.kind())
                        .append(", target=").append(st.targetVar())
                        .append(", reads=").append(st.readVars())
                        .append(st.fieldName() != null ? ", field=" + st.fieldName() : "")
                        .append(st.expr() != null ? ", expr=" + st.expr().op() + st.expr().operands() : "")
                        .append("\n");
            }
        }
        sb.append("\n");

        sb.append("### Method IR\n```text\n");
        sb.append(HybridPrompt.formatIrForPrompt(irMethod, focusLines, maxIrChars));
        sb.append("\n```\n");

        return sb.toString();
    }
}
