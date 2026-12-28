package com.mapper.publisher;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.mapper.core.model.AnalysisRequest;
import com.mapper.core.model.FrameworkDescriptor;
import com.mapper.core.model.IrIndex;
import com.mapper.core.model.IrMethod;
import com.mapper.core.model.LlmStats;
import com.mapper.core.model.MappingEntry;
import com.mapper.core.model.MappingMode;
import com.mapper.core.model.MappingReport;
import com.mapper.core.model.MethodKey;
import com.mapper.core.spi.ResultPublisher;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

// writes verified mappings, reachable raw IR dumps, and diagnostics under outputs/<project>/[<mode>/]<fw>/
public class JsonResultPublisher implements ResultPublisher {

    private final ObjectMapper objectMapper;

    public JsonResultPublisher() {
        this.objectMapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    }

    @Override
    public void publish(
            AnalysisRequest request,
            FrameworkDescriptor descriptor,
            IrIndex analysisOutput,
            MappingReport mappingReport
    ) {
        Path projectOut = request.outputRoot().resolve(request.projectName());
        Path fwDir = projectOut.resolve(mappingReport.mode().id()).resolve(descriptor.id());
        Path irDir = fwDir.resolve("ir");
        Path diagnosticsDir = fwDir.resolve("diagnostics");

        try {
            Files.createDirectories(irDir);
            Files.createDirectories(diagnosticsDir);

            int[] counts = writeVerifiedMappings(fwDir, descriptor, mappingReport);
            writeRawIr(irDir, descriptor, analysisOutput);
            writeDiagnostics(diagnosticsDir, descriptor, request, mappingReport, counts[0], counts[1]);
        } catch (IOException ex) {
            throw new UncheckedIOException("failed to publish results to " + fwDir, ex);
        }
    }

    // writes only verified mappings using the framework's native variable field name and returns {published, identity}
    private int[] writeVerifiedMappings(Path fwDir, FrameworkDescriptor descriptor, MappingReport report)
            throws IOException {
        Map<String, List<Map<String, Object>>> methodMap = new LinkedHashMap<>();
        String nativeField = descriptor.variableFieldName();
        int publishedCount = 0;
        int identityCount = 0;

        for (Map.Entry<MethodKey, List<MappingEntry>> entry : report.mappedByMethod().entrySet()) {
            List<Map<String, Object>> rows = new ArrayList<>();
            for (MappingEntry m : entry.getValue()) {
                // skip identity mappings where the IR variable already kept its exact source name
                if (m.irVariable().equals(m.srcVariable())) {
                    identityCount++;
                    continue;
                }
                // skip compiler-generated synthetic outer-class link and capture names (this$0, val$x)
                if (m.srcVariable().startsWith("this$") || m.srcVariable().startsWith("val$")) {
                    continue;
                }
                publishedCount++;
                Map<String, Object> row = new LinkedHashMap<>();
                row.put(nativeField, m.irVariable());
                row.put("src-variable", m.srcVariable());
                row.put("line", m.line());
                rows.add(row);
            }
            if (!rows.isEmpty()) {
                methodMap.put(entry.getKey().signature(), rows);
            }
        }

        Path mappingFile = fwDir.resolve(descriptor.id() + "-variable-mapping.json");
        objectMapper.writeValue(mappingFile.toFile(), methodMap);
        return new int[]{publishedCount, identityCount};
    }

    // saves each reachable method's raw IR text under ir/<package>/<Class>/
    private void writeRawIr(Path irDir, FrameworkDescriptor descriptor, IrIndex output)
            throws IOException {
        Path normalizedRoot = irDir.toAbsolutePath().normalize();
        String ext = descriptor.irFileExtension();
        for (Map.Entry<MethodKey, IrMethod> entry : output.reachableMethods().entrySet()) {
            MethodKey key = entry.getKey();
            String classPath = key.className().replace('.', '/');
            String safeMethod = sanitizeFileName(key.methodName() + "_" + Integer.toHexString(key.signature().hashCode()));
            Path outFile = normalizedRoot.resolve(classPath).resolve(safeMethod + ext).normalize();
            if (!outFile.startsWith(normalizedRoot)) {
                throw new IOException("Refusing to write outside IR directory: " + outFile);
            }
            Files.createDirectories(outFile.getParent());
            String content = entry.getValue().rawIr() == null ? "" : entry.getValue().rawIr();
            Files.writeString(outFile, content, StandardCharsets.UTF_8);
        }
    }

    // writes summary, unmapped/ambiguous details, missing source list, LLM telemetry, and errors if any
    private void writeDiagnostics(
            Path diagnosticsDir,
            FrameworkDescriptor descriptor,
            AnalysisRequest request,
            MappingReport report,
            int publishedCount,
            int identityCount
    ) throws IOException {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("project", request.projectName());
        summary.put("mode", report.mode().id());
        summary.put("framework", descriptor.id());
        summary.put("mainClass", request.mainClass());
        summary.put("reachableMethods", report.reachableMethodCount());
        summary.put("publishedMappings", publishedCount);
        summary.put("preservedIdentity", identityCount);
        summary.put("syntheticVariables", report.syntheticVariableCount());
        summary.put("unmappedVariables", report.unmappedVariableCount());
        summary.put("ambiguousVariables", report.ambiguousVariableCount());
        summary.put("syntheticMethods", report.syntheticMethods().size());
        summary.put("missingSourceMethods", report.missingSourceMethods().size());
        summary.put("errors", report.errors().size());

        MappingReport.TimingStats timing = report.timing();
        if (timing != null) {
            Map<String, Object> timingMap = new LinkedHashMap<>();
            timingMap.put("sourceParseMillis", timing.sourceParseMillis());
            timingMap.put("irExtractMillis", timing.irExtractMillis());
            timingMap.put("matchingMillis", timing.matchingMillis());
            timingMap.put("totalMillis", timing.totalMillis());
            summary.put("timing", timingMap);
        }

        LlmStats llm = report.llmStats();
        if (report.mode() != MappingMode.DETERMINISTIC && llm != null) {
            summary.put("llmProvider", llm.providerId());
            summary.put("llmModel", llm.modelId());
            summary.put("llmMethodsQueried", llm.methodsQueried());
            summary.put("llmApiCalls", llm.apiCalls());
            summary.put("llmCacheHits", llm.cacheHits());
            summary.put("llmPromptTokens", llm.promptTokens());
            summary.put("llmCachedPromptTokens", llm.cachedPromptTokens());
            summary.put("llmCompletionTokens", llm.completionTokens());
            summary.put("llmEstimatedCostUsd", llm.estimatedCostUsd());
            summary.put("llmSuggestionsAccepted", llm.suggestionsAccepted());
            summary.put("llmSuggestionsRejected", llm.suggestionsRejected());
            summary.put("llmCascadeUnlockedByDet", llm.cascadeUnlockedByDet());
        }

        objectMapper.writeValue(diagnosticsDir.resolve("summary.json").toFile(), summary);
        objectMapper.writeValue(diagnosticsDir.resolve("unmapped-variables.json").toFile(), report.unmappedVariables());
        objectMapper.writeValue(diagnosticsDir.resolve("synthetic-variables.json").toFile(), report.syntheticVariables());
        objectMapper.writeValue(diagnosticsDir.resolve("missing-source.json").toFile(), report.missingSourceMethods());
        objectMapper.writeValue(diagnosticsDir.resolve("synthetic-methods.json").toFile(), report.syntheticMethods());

        if (report.mode() != MappingMode.DETERMINISTIC && llm != null) {
            Map<String, Object> llmStatsMap = new LinkedHashMap<>();
            llmStatsMap.put("provider", llm.providerId());
            llmStatsMap.put("model", llm.modelId());
            llmStatsMap.put("methodsQueried", llm.methodsQueried());
            llmStatsMap.put("apiCalls", llm.apiCalls());
            llmStatsMap.put("cacheHits", llm.cacheHits());
            llmStatsMap.put("promptTokens", llm.promptTokens());
            llmStatsMap.put("cachedPromptTokens", llm.cachedPromptTokens());
            llmStatsMap.put("completionTokens", llm.completionTokens());
            llmStatsMap.put("estimatedCostUsd", llm.estimatedCostUsd());
            llmStatsMap.put("totalLatencyMillis", llm.totalLatencyMillis());
            llmStatsMap.put("suggestionsAccepted", llm.suggestionsAccepted());
            llmStatsMap.put("suggestionsRejected", llm.suggestionsRejected());
            llmStatsMap.put("cascadeUnlockedByDet", llm.cascadeUnlockedByDet());
            llmStatsMap.put("methodCosts", llm.methodCosts());

            objectMapper.writeValue(diagnosticsDir.resolve("llm-stats.json").toFile(), llmStatsMap);
            objectMapper.writeValue(diagnosticsDir.resolve("llm-rejected.json").toFile(), llm.rejectedSuggestions());
            objectMapper.writeValue(diagnosticsDir.resolve("mapping-provenance.json").toFile(), llm.provenanceByMethod());
        }

        Path errorsFile = diagnosticsDir.resolve("errors.json");
        if (!report.errors().isEmpty()) {
            objectMapper.writeValue(errorsFile.toFile(), report.errors());
        } else {
            Files.deleteIfExists(errorsFile);
        }
    }

    private String sanitizeFileName(String name) {
        return name.replaceAll("[^a-zA-Z0-9._-]", "_");
    }
}
