package com.mapper.core.pipeline;

import com.mapper.core.matching.VariableMatcher;
import com.mapper.core.model.AnalysisRequest;
import com.mapper.core.model.IrIndex;
import com.mapper.core.model.MappingMode;
import com.mapper.core.model.MappingReport;
import com.mapper.core.model.SourceIndex;
import com.mapper.core.spi.FrameworkAnalyzer;
import com.mapper.core.spi.LlmModeEngine;
import com.mapper.core.spi.ResultPublisher;
import com.mapper.core.spi.SourceAnalyzer;

import java.nio.file.Path;
import java.util.ServiceLoader;

// coordinates source parsing, plugin IR extraction, matching, and publication without knowing framework types
public class MappingPipeline {

    private final SourceAnalyzer sourceAnalyzer;
    private final VariableMatcher matcher;
    private final ResultPublisher publisher;

    private Path cachedSourceDir;
    private SourceIndex cachedSourceIndex;

    public MappingPipeline(SourceAnalyzer sourceAnalyzer, VariableMatcher matcher, ResultPublisher publisher) {
        this.sourceAnalyzer = sourceAnalyzer;
        this.matcher = matcher;
        this.publisher = publisher;
    }

    public MappingReport run(AnalysisRequest request, FrameworkAnalyzer framework) {
        return run(request, framework, MappingMode.DETERMINISTIC, false, ProgressListener.NOOP);
    }

    public MappingReport run(AnalysisRequest request, FrameworkAnalyzer framework, ProgressListener listener) {
        return run(request, framework, MappingMode.DETERMINISTIC, false, listener);
    }

    public MappingReport run(
            AnalysisRequest request,
            FrameworkAnalyzer framework,
            MappingMode mode,
            boolean dryRun,
            ProgressListener listener
    ) {
        ProgressListener cb = listener == null ? ProgressListener.NOOP : listener;
        MappingMode activeMode = mode == null ? MappingMode.DETERMINISTIC : mode;

        // load the LLM plugin only when running hybrid or pure llm mode
        LlmModeEngine llmEngine = null;
        if (activeMode != MappingMode.DETERMINISTIC) {
            llmEngine = ServiceLoader.load(LlmModeEngine.class).findFirst().orElseThrow(() ->
                    new IllegalStateException("Mode '" + activeMode.id()
                            + "' requires the llm-mapper module on the classpath (use -Pllm-mapper)."));
            llmEngine.prepare(activeMode, dryRun);
        }

        cb.onStageStart(1, 4, "Source parsing");
        long t0 = System.nanoTime();
        SourceIndex sourceMap = getOrParseSource(request);
        long parseMs = elapsedMillis(t0);
        cb.onStageDone(1, 4, "Source parsing", parseMs, sourceMap.methods().size() + " methods");

        cb.onStageStart(2, 4, "IR extraction");
        t0 = System.nanoTime();
        IrIndex analysisOutput = framework.analyze(request);
        long irMs = elapsedMillis(t0);
        cb.onStageDone(2, 4, "IR extraction", irMs, analysisOutput.reachableMethods().size() + " reachable");

        cb.onStageStart(3, 4, "Variable matching (" + activeMode.id() + ")");
        t0 = System.nanoTime();
        MappingReport report;
        if (activeMode == MappingMode.DETERMINISTIC) {
            report = matcher.match(sourceMap, analysisOutput, cb, framework::isSyntheticConstantHolder);
        } else {
            report = llmEngine.runMode(activeMode, dryRun, request, framework, sourceMap, analysisOutput, matcher, cb);
        }
        long matchMs = elapsedMillis(t0);
        report = report.withTiming(new MappingReport.TimingStats(parseMs, irMs, matchMs, parseMs + irMs + matchMs));
        cb.onStageDone(3, 4, "Variable matching (" + activeMode.id() + ")", matchMs,
                report.reachableMethodCount() + "/" + report.reachableMethodCount() + " methods");

        cb.onStageStart(4, 4, "Publishing outputs");
        t0 = System.nanoTime();
        if (!dryRun) {
            publisher.publish(request, framework.descriptor(), analysisOutput, report);
        }
        Path outDir = request.outputRoot().resolve(request.projectName()).resolve(activeMode.id()).resolve(framework.descriptor().id());
        cb.onStageDone(4, 4, "Publishing outputs", elapsedMillis(t0), dryRun ? "dry-run (no files written)" : outDir.toString());

        return report;
    }

    // reuses the parsed source index when multiple frameworks analyze the same folder
    private SourceIndex getOrParseSource(AnalysisRequest request) {
        Path norm = request.sourceDir() == null ? null : request.sourceDir().toAbsolutePath().normalize();
        if (norm != null && norm.equals(cachedSourceDir) && cachedSourceIndex != null) {
            return cachedSourceIndex;
        }
        SourceIndex parsed = sourceAnalyzer.analyze(request);
        this.cachedSourceDir = norm;
        this.cachedSourceIndex = parsed;
        return parsed;
    }

    private static long elapsedMillis(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }
}
