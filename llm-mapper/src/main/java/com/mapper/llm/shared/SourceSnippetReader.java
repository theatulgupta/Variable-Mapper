package com.mapper.llm.shared;

import com.mapper.core.model.SourceMethod;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

// reads and formats line-numbered Java method snippets from disk with file-level caching
public final class SourceSnippetReader {

    private static final int HUGE_METHOD_LINE_THRESHOLD = 220;
    private static final int WINDOW_RADIUS = 20;

    private final Path sourceDir;
    private final Map<Path, List<String>> fileLinesCache = new ConcurrentHashMap<>();

    public SourceSnippetReader(Path sourceDir) {
        this.sourceDir = sourceDir;
    }

    // returns the full line-numbered method source ("154 | ...") or a windowed slice around target lines if huge
    public String readMethodSnippet(SourceMethod method, Set<Integer> focusLines) {
        List<String> lines = loadLines(method);
        if (lines.isEmpty()) {
            return "// source file not available on disk; using AST summary\n" + buildAstFallback(method);
        }
        int start = Math.max(1, method.startLine());
        int end = method.endLine() >= start ? Math.min(lines.size(), method.endLine()) : lines.size();
        if (start > lines.size()) {
            return buildAstFallback(method);
        }

        boolean shouldWindow = (end - start + 1) > HUGE_METHOD_LINE_THRESHOLD
                && focusLines != null
                && !focusLines.isEmpty();

        if (!shouldWindow) {
            StringBuilder sb = new StringBuilder();
            for (int lineNo = start; lineNo <= end; lineNo++) {
                sb.append(String.format("%5d | %s%n", lineNo, lines.get(lineNo - 1)));
            }
            return sb.toString();
        }

        // for huge methods in hybrid mode, include the method header + +/-20 line windows around target lines
        Set<Integer> included = new TreeSet<>();
        for (int lineNo = start; lineNo <= Math.min(end, start + 10); lineNo++) {
            included.add(lineNo);
        }
        for (int focus : focusLines) {
            int lo = Math.max(start, focus - WINDOW_RADIUS);
            int hi = Math.min(end, focus + WINDOW_RADIUS);
            for (int lineNo = lo; lineNo <= hi; lineNo++) {
                included.add(lineNo);
            }
        }

        StringBuilder sb = new StringBuilder();
        int prev = -1;
        for (int lineNo : included) {
            if (prev != -1 && lineNo > prev + 1) {
                sb.append("  ... | // [lines ").append(prev + 1).append("..").append(lineNo - 1).append(" omitted]\n");
            }
            sb.append(String.format("%5d | %s%n", lineNo, lines.get(lineNo - 1)));
            prev = lineNo;
        }
        return sb.toString();
    }

    private List<String> loadLines(SourceMethod method) {
        if (sourceDir == null) {
            return List.of();
        }
        Path file = resolveSourceFile(method);
        if (file == null || !Files.isRegularFile(file)) {
            return List.of();
        }
        return fileLinesCache.computeIfAbsent(file, p -> {
            try {
                return Files.readAllLines(p, StandardCharsets.UTF_8);
            } catch (IOException ex) {
                return List.of();
            }
        });
    }

    private Path resolveSourceFile(SourceMethod method) {
        if (method.relativePath() != null && !method.relativePath().isBlank()) {
            Path direct = sourceDir.resolve(method.relativePath()).normalize();
            if (Files.isRegularFile(direct)) {
                return direct;
            }
        }
        String className = method.methodKey().className();
        int dollar = className.indexOf('$');
        String topLevel = dollar > 0 ? className.substring(0, dollar) : className;
        Path inferred = sourceDir.resolve(topLevel.replace('.', '/') + ".java").normalize();
        return Files.isRegularFile(inferred) ? inferred : null;
    }

    private static String buildAstFallback(SourceMethod method) {
        StringBuilder sb = new StringBuilder();
        sb.append("// Method: ").append(method.methodKey().signature()).append("\n");
        method.variables().forEach(v -> sb.append("// Var: ").append(v.type()).append(" ").append(v.name())
                .append(" (lines ").append(v.scope().start()).append("-").append(v.scope().end()).append(")\n"));
        method.expressions().forEach(e -> sb.append(String.format("%5d | %s%n", e.startLine(), e.text())));
        return sb.toString();
    }
}
