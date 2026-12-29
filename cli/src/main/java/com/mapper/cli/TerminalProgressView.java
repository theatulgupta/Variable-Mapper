package com.mapper.cli;

import com.mapper.core.model.AnalysisRequest;
import com.mapper.core.model.LlmStats;
import com.mapper.core.model.MappingEntry;
import com.mapper.core.model.MappingMode;
import com.mapper.core.model.MappingReport;
import com.mapper.core.model.MethodKey;
import com.mapper.core.pipeline.ProgressListener;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

// renders a clean, aligned terminal UI with optional ANSI color (auto-off when piped or NO_COLOR is set)
final class TerminalProgressView implements ProgressListener {

    private static final int WIDTH = 92;
    private static final int BAR_WIDTH = 20;
    private static final int DEFAULT_REVIEW_LIMIT = 10;

    private static final String RESET = "\u001B[0m";
    private static final String BOLD = "\u001B[1m";
    private static final String DIM = "\u001B[90m";
    private static final String CYAN = "\u001B[36m";
    private static final String GREEN = "\u001B[32m";
    private static final String YELLOW = "\u001B[33m";
    private static final String RED = "\u001B[31m";

    private final boolean interactive;
    private final boolean color;
    private final boolean showMethods;
    private final boolean compact;
    private final Path workingDir;

    private String currentFramework = "";
    private int completedMethods;
    private int totalMethods;
    private long lastDrawNanos;
    private final List<MethodRow> methodRows = new ArrayList<>();

    TerminalProgressView(boolean showMethods, boolean compact) {
        boolean isTty = System.console() != null && !"dumb".equalsIgnoreCase(System.getenv("TERM"));
        this.interactive = isTty && System.getenv("NO_COLOR") == null;
        this.color = this.interactive;
        this.showMethods = showMethods;
        this.compact = compact;
        this.workingDir = Path.of("").toAbsolutePath().normalize();
    }

    // renders the startup banner summarizing project paths, scope, mode, and selected frameworks
    void printStartupCard(
            String projectName,
            AnalysisRequest request,
            List<String> frameworkIds,
            MappingMode mode,
            boolean dryRun
    ) {
        String scope = request.allAppMethods()
                ? "all app methods"
                : "reachable from main (" + request.callGraphAlgorithm() + ")";
        String modeLabel = switch (mode) {
            case DETERMINISTIC -> "deterministic";
            case HYBRID -> "hybrid (deterministic + LLM)";
            case LLM -> "llm (full method)";
        } + (dryRun ? " [dry-run]" : "");

        String innerRule = "─".repeat(WIDTH - 2);
        System.out.println();
        System.out.println(c(DIM, "╭" + innerRule + "╮"));
        String title = "Variable Mapper";
        System.out.println(c(DIM, "│") + "  " + c(BOLD, title) + " ".repeat(Math.max(0, WIDTH - 4 - title.length())) + c(DIM, "│"));
        System.out.println(c(DIM, "├" + innerRule + "┤"));
        printCardRow("Project", projectName + " (" + request.mainClass() + ")");
        printCardRow("Mode", modeLabel);
        printCardRow("Scope", scope);
        printCardRow("Source", displayPath(request.sourceDir(), workingDir));
        printCardRow("Classes", displayPath(request.classesDir(), workingDir));
        printCardRow("Frameworks", String.join(", ", frameworkIds));
        printCardRow("Output", displayPath(request.outputRoot().resolve(projectName), workingDir));
        System.out.println(c(DIM, "╰" + innerRule + "╯"));
    }

    private void printCardRow(String label, String value) {
        int labelWidth = 12;
        int maxVal = WIDTH - 6 - labelWidth;
        String val = truncate(value, maxVal);
        String paddedVal = padRight(val, maxVal);
        System.out.println(c(DIM, "│") + "  " + c(DIM, padRight(label, labelWidth)) + paddedVal + "  " + c(DIM, "│"));
    }

    void printFrameworkHeader(String id, int index, int total) {
        this.currentFramework = id;
        this.completedMethods = 0;
        this.totalMethods = 0;
        this.lastDrawNanos = 0L;
        this.methodRows.clear();
        String tag = total > 1 ? String.format(" (%d/%d)", index, total) : "";
        System.out.println();
        System.out.println(c(CYAN + BOLD, "▸ " + id) + c(DIM, tag));
    }

    @Override
    public void onStageStart(int stage, int totalStages, String label) {
        if (!interactive) {
            return;
        }
        String stepText = stepDescription(stage, totalStages, label);
        System.out.printf("\r  %s %s", padRight(stepText, 44), c(DIM, "running..."));
        System.out.flush();
    }

    @Override
    public void onStageDone(int stage, int totalStages, String label, long elapsedMillis, String detail) {
        String stepText = stepDescription(stage, totalStages, label);
        String time = formatSeconds(elapsedMillis);
        String info = (detail == null || detail.isBlank()) ? time : time + " · " + detail;
        String prefix = interactive ? "\r" : "";
        String ok = c(GREEN, "done");
        String plainTail = "  (" + info + ")";
        int pad = Math.max(0, 32 - plainTail.length());
        System.out.printf("%s  %s %s%s%s%n", prefix, padRight(stepText, 44), ok, c(DIM, plainTail), " ".repeat(pad));

        if (stage == 3 && !compact && !methodRows.isEmpty()) {
            printMethodBreakdown();
        }
    }

    @Override
    public void onMatchingStart(int totalMethods) {
        this.totalMethods = totalMethods;
        this.completedMethods = 0;
        this.methodRows.clear();
        if (interactive && totalMethods > 0) {
            drawSingleLineProgress("");
        }
    }

    @Override
    public void onMethodStart(int index, int totalMethods, MethodKey methodKey, int variableCount) {
        if (!interactive) {
            return;
        }
        long now = System.nanoTime();
        if (now - lastDrawNanos >= 40_000_000L) {
            drawSingleLineProgress(shortMethod(methodKey));
            this.lastDrawNanos = now;
        }
    }

    @Override
    public void onVariableResolved(MethodKey methodKey, String irVariable, String srcOrReason, int line, String status) {
        // intentionally no-op: single-line progress avoids flicker and scroll spam
    }

    @Override
    public synchronized void onLlmAttempt(
            MethodKey methodKey,
            int attempt,
            int maxAttempts,
            int targetCount,
            boolean fromCache,
            long latencyMillis
    ) {
        onLlmAttempt(methodKey, attempt, maxAttempts, targetCount, fromCache, latencyMillis, 0.0, 0.0);
    }

    @Override
    public synchronized void onLlmAttempt(
            MethodKey methodKey,
            int attempt,
            int maxAttempts,
            int targetCount,
            boolean fromCache,
            long latencyMillis,
            double callCostUsd,
            double runningTotalCostUsd
    ) {
        String method = padRight(truncate(shortMethod(methodKey), 44), 44);
        String timing = fromCache ? "cache" : formatSeconds(latencyMillis);
        String cost = (!fromCache && (callCostUsd > 0.0 || runningTotalCostUsd > 0.0))
                ? String.format(Locale.ROOT, " · $%.5f (total $%.5f)", callCostUsd, runningTotalCostUsd)
                : "";
        String meta = String.format(Locale.ROOT, "try %d/%d · %d var%s · %s%s",
                attempt, maxAttempts, targetCount, targetCount == 1 ? "" : "s", timing, cost);
        System.out.printf("%n  %s %s %s%n", c(CYAN, "[llm]"), method, c(DIM, meta));
    }

    @Override
    public synchronized void onLlmCheck(
            MethodKey methodKey,
            int attempt,
            String irVariable,
            String target,
            boolean passed,
            String detail
    ) {
        String badge = passed ? c(GREEN, "pass") : c(RED, "fail");
        String mapping = padRight(truncate(irVariable + " -> " + target, 40), 40);
        String note = (detail == null || detail.isBlank()) ? "" : "  " + c(passed ? DIM : RED, truncate(detail, 48));
        System.out.printf("    %s %s  %s%s%n", c(DIM, "│"), badge, mapping, note);
    }

    @Override
    public synchronized void onLlmRetry(MethodKey methodKey, int nextAttempt, int maxAttempts, int failedCount) {
        String msg = String.format("retry %d item%s with feedback -> try %d/%d",
                failedCount, failedCount == 1 ? "" : "s", nextAttempt, maxAttempts);
        System.out.printf("    %s %s%n", c(DIM, "└"), c(YELLOW, msg));
    }

    @Override
    public void onMethodDone(
            int index,
            int totalMethods,
            MethodKey methodKey,
            int published,
            int identity,
            int synthetic,
            int unmapped,
            int ambiguous
    ) {
        this.completedMethods = index;
        this.totalMethods = totalMethods;
        this.methodRows.add(new MethodRow(
                shortMethod(methodKey),
                published + identity,
                unmapped,
                ambiguous
        ));

        if (interactive) {
            long now = System.nanoTime();
            if (index == totalMethods || now - lastDrawNanos >= 25_000_000L) {
                drawSingleLineProgress(shortMethod(methodKey));
                this.lastDrawNanos = now;
            }
        }
    }

    // redraws the single-line ANSI progress bar when running on an interactive terminal
    private void drawSingleLineProgress(String currentMethodName) {
        int safeTotal = Math.max(totalMethods, 1);
        int done = Math.min(Math.max(completedMethods, 0), safeTotal);
        int pct = (int) ((done * 100L) / safeTotal);
        int filled = (int) ((done * (long) BAR_WIDTH) / safeTotal);
        String bar = c(CYAN, "━".repeat(Math.max(0, filled))) + c(DIM, "─".repeat(Math.max(0, BAR_WIDTH - filled)));
        String stepText = padRight(stepDescription(3, 4, "Matching variables"), 44);
        String tail = currentMethodName == null || currentMethodName.isEmpty()
                ? ""
                : " " + truncate(currentMethodName, 22);
        System.out.printf("\r  %s %s %3d%% (%d/%d)%s",
                stepText, bar, pct, done, safeTotal, c(DIM, padRight(tail, 23)));
        System.out.flush();
    }

    // prints per-method resolution counts, showing only flagged methods in compact mode
    private void printMethodBreakdown() {
        List<MethodRow> needingReview = methodRows.stream()
                .filter(MethodRow::needsReview)
                .sorted(Comparator.comparingInt(MethodRow::unresolvedCount).reversed()
                        .thenComparing(MethodRow::name))
                .toList();

        int total = methodRows.size();
        int cleanCount = total - needingReview.size();

        System.out.println();
        if (showMethods) {
            System.out.printf("  %s%n", c(BOLD, "All methods (" + total + "):"));
            for (MethodRow row : methodRows) {
                System.out.printf("    %s %4d mapped   %3d unmapped   %3d ambiguous%n",
                        padRight(truncate(row.name(), 46), 46), row.mapped(), row.unmapped(), row.ambiguous());
            }
        } else if (needingReview.isEmpty()) {
            System.out.printf("  %s%n", c(GREEN, "All " + total + " methods matched cleanly (0 unmapped, 0 ambiguous)."));
        } else {
            System.out.printf("  %s%n", c(BOLD, "Methods needing review (" + needingReview.size() + " of " + total + "):"));
            int limit = Math.min(needingReview.size(), DEFAULT_REVIEW_LIMIT);
            for (int i = 0; i < limit; i++) {
                MethodRow row = needingReview.get(i);
                System.out.printf("    %s %4d mapped   %3d unmapped   %3d ambiguous%n",
                        padRight(truncate(row.name(), 46), 46), row.mapped(), row.unmapped(), row.ambiguous());
            }
            if (needingReview.size() > limit) {
                System.out.printf("    %s%n", c(DIM, "... and " + (needingReview.size() - limit) + " more (pass --show-methods to list all)"));
            }
            if (cleanCount > 0) {
                System.out.printf("  %s%n", c(DIM, "All other " + cleanCount + " methods matched cleanly."));
            }
        }
        System.out.println();
    }

    // prints the final cross-framework comparison table after all runs complete
    void printSummaryTable(List<RunSummary> summaries, Path outputRoot) {
        String rule = c(DIM, "─".repeat(WIDTH));
        System.out.println();
        System.out.println(c(BOLD, "Summary"));
        System.out.println(rule);
        System.out.println(c(DIM, String.format("%-10s %8s %9s %10s %10s %9s %10s %10s %8s",
                "Framework", "Methods", "Mapped", "Same Name", "Synthetic", "Unmapped", "Ambiguous", "Resolved", "Time")));
        System.out.println(rule);

        int totalErrors = 0;
        for (RunSummary s : summaries) {
            MappingReport r = s.report();
            totalErrors += r.errors().size();
            int sameName = 0;
            int mapped = 0;
            for (List<MappingEntry> entries : r.mappedByMethod().values()) {
                for (MappingEntry e : entries) {
                    if (e.srcVariable().startsWith("this$") || e.srcVariable().startsWith("val$")) {
                        continue;
                    }
                    if (e.irVariable().equals(e.srcVariable())) {
                        sameName++;
                    } else {
                        mapped++;
                    }
                }
            }
            int unmapped = r.unmappedVariableCount();
            int ambiguous = r.ambiguousVariableCount();
            int nonSynthetic = mapped + sameName + unmapped + ambiguous;
            double resolvedPct = nonSynthetic > 0 ? ((mapped + sameName) * 100.0) / nonSynthetic : 100.0;

            String pctStr = padLeft(String.format(Locale.ROOT, "%.1f%%", resolvedPct), 10);
            String ambStr = padLeft(String.format(Locale.ROOT, "%,d", ambiguous), 10);
            String coloredPct = c(resolvedPct >= 99.0 ? GREEN : (resolvedPct >= 90.0 ? CYAN : YELLOW), pctStr);
            String coloredAmb = ambiguous == 0 ? c(GREEN, ambStr) : c(YELLOW, ambStr);

            System.out.printf(Locale.ROOT, "%s %,8d %,9d %,10d %,10d %,9d %s %s %8s%n",
                    c(BOLD, padRight(s.frameworkId(), 10)),
                    r.reachableMethodCount(),
                    mapped,
                    sameName,
                    r.syntheticVariableCount(),
                    unmapped,
                    coloredAmb,
                    coloredPct,
                    formatSeconds(s.totalMillis()));
        }
        System.out.println(rule);

        printLlmUsageTable(summaries, rule);

        String savedLine = "Saved to " + displayPath(outputRoot, workingDir) + "/";
        if (totalErrors > 0) {
            System.out.println(savedLine + "  " + c(RED, "(" + totalErrors + " error" + (totalErrors == 1 ? "" : "s") + ")"));
        } else {
            System.out.println(c(DIM, savedLine));
        }
        System.out.println();
    }

    // prints token usage, cache hits, cost, and sanity-check rejections for LLM/hybrid runs
    private void printLlmUsageTable(List<RunSummary> summaries, String rule) {
        List<RunSummary> llmRuns = summaries.stream()
                .filter(s -> s.report().mode() != MappingMode.DETERMINISTIC
                        && s.report().llmStats() != null
                        && (s.report().llmStats().apiCalls() > 0
                            || s.report().llmStats().cacheHits() > 0
                            || s.report().llmStats().promptTokens() > 0))
                .toList();
        if (llmRuns.isEmpty()) {
            return;
        }
        System.out.println();
        System.out.println(c(BOLD, "LLM Usage"));
        System.out.println(rule);
        System.out.println(c(DIM, String.format("%-10s %-14s %6s %7s %12s %11s %11s %13s",
                "Framework", "Model", "Calls", "Cache", "Input", "Cached", "Output", "Cost")));
        System.out.println(rule);

        int totCalls = 0;
        int totCache = 0;
        int totIn = 0;
        int totCached = 0;
        int totOut = 0;
        double totCost = 0.0;
        for (RunSummary s : llmRuns) {
            LlmStats llm = s.report().llmStats();
            totCalls += llm.apiCalls();
            totCache += llm.cacheHits();
            totIn += llm.promptTokens();
            totCached += llm.cachedPromptTokens();
            totOut += llm.completionTokens();
            totCost += llm.estimatedCostUsd();
            System.out.printf(Locale.ROOT, "%s %-14s %,6d %,7d %,12d %,11d %,11d %s%n",
                    c(BOLD, padRight(s.frameworkId(), 10)),
                    truncate(llm.modelId(), 14),
                    llm.apiCalls(),
                    llm.cacheHits(),
                    llm.promptTokens(),
                    llm.cachedPromptTokens(),
                    llm.completionTokens(),
                    c(GREEN, padLeft(String.format(Locale.ROOT, "$%.5f", llm.estimatedCostUsd()), 13)));
        }
        if (llmRuns.size() > 1) {
            System.out.println(rule);
            System.out.printf(Locale.ROOT, "%s %-14s %,6d %,7d %,12d %,11d %,11d %s%n",
                    c(BOLD, padRight("TOTAL", 10)),
                    "",
                    totCalls,
                    totCache,
                    totIn,
                    totCached,
                    totOut,
                    c(BOLD + GREEN, padLeft(String.format(Locale.ROOT, "$%.5f", totCost), 13)));
        }
        System.out.println(rule);
    }

    private String stepDescription(int stage, int totalStages, String rawLabel) {
        String readable = switch (stage) {
            case 1 -> "Parsing Java source";
            case 2 -> "Extracting IR (" + currentFramework + ")";
            case 3 -> "Matching variables";
            case 4 -> "Saving outputs";
            default -> rawLabel;
        };
        return String.format("[%d/%d] %s", stage, totalStages, readable);
    }

    private String c(String ansi, String text) {
        return color ? (ansi + text + RESET) : text;
    }

    private static String padRight(String s, int width) {
        return s.length() >= width ? s : s + " ".repeat(width - s.length());
    }

    private static String padLeft(String s, int width) {
        return s.length() >= width ? s : " ".repeat(width - s.length()) + s;
    }

    private static String displayPath(Path path, Path base) {
        if (path == null) {
            return "";
        }
        Path norm = path.toAbsolutePath().normalize();
        if (norm.startsWith(base)) {
            Path rel = base.relativize(norm);
            String s = rel.toString().replace('\\', '/');
            return s.isEmpty() ? "." : s;
        }
        String home = System.getProperty("user.home");
        if (home != null && !home.isBlank()) {
            Path homePath = Path.of(home).toAbsolutePath().normalize();
            if (norm.startsWith(homePath)) {
                return "~/" + homePath.relativize(norm).toString().replace('\\', '/');
            }
        }
        return norm.getFileName() == null ? norm.toString() : norm.getFileName().toString();
    }

    private static String shortMethod(MethodKey key) {
        String cls = key.className();
        int dot = cls.lastIndexOf('.');
        String simpleCls = dot >= 0 ? cls.substring(dot + 1) : cls;
        List<String> params = key.paramTypes().stream().map(TerminalProgressView::simpleType).toList();
        return simpleCls + "." + key.methodName() + "(" + String.join(", ", params) + ")";
    }

    private static String simpleType(String raw) {
        int dot = raw.lastIndexOf('.');
        return dot >= 0 ? raw.substring(dot + 1) : raw;
    }

    private static String formatSeconds(long millis) {
        return String.format(Locale.ROOT, "%.1fs", millis / 1000.0);
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, Math.max(0, max - 1)) + "…";
    }

    private record MethodRow(String name, int mapped, int unmapped, int ambiguous) {
        boolean needsReview() {
            return unmapped > 0 || ambiguous > 0;
        }

        int unresolvedCount() {
            return unmapped + ambiguous;
        }
    }

    record RunSummary(String frameworkId, MappingReport report, long totalMillis) {
    }
}
