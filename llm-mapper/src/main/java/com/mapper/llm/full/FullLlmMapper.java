package com.mapper.llm.full;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mapper.core.matching.LlmSanityChecker;
import com.mapper.core.matching.SyntheticTempClassifier;
import com.mapper.core.model.AnalysisRequest;
import com.mapper.core.model.DiagnosticError;
import com.mapper.core.model.IrIndex;
import com.mapper.core.model.IrMethod;
import com.mapper.core.model.IrVariable;
import com.mapper.core.model.LlmRequest;
import com.mapper.core.model.LlmResponse;
import com.mapper.core.model.LlmStats;
import com.mapper.core.model.MappingEntry;
import com.mapper.core.model.MappingMode;
import com.mapper.core.model.MappingReport;
import com.mapper.core.model.MethodKey;
import com.mapper.core.model.SourceIndex;
import com.mapper.core.model.SourceMethod;
import com.mapper.core.model.UnresolvedEntry;
import com.mapper.core.pipeline.ProgressListener;
import com.mapper.core.spi.FrameworkAnalyzer;
import com.mapper.core.spi.LlmClient;
import com.mapper.core.spi.LlmPricingPolicy;
import com.mapper.llm.hybrid.HybridResolver;
import com.mapper.llm.shared.EnvConfig;
import com.mapper.llm.shared.LlmCostEstimator;
import com.mapper.llm.shared.SourceSnippetReader;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.DoubleAdder;

// executes pure end-to-end LLM variable mapping gated by LlmSanityChecker
public final class FullLlmMapper {

    private final LlmClient client;
    private final EnvConfig config;
    private final LlmPricingPolicy pricingPolicy;
    private final ObjectMapper objectMapper;

    public FullLlmMapper(LlmClient client, EnvConfig config) {
        this(client, config, LlmCostEstimator.fromEnv(config, client.modelId()));
    }

    public FullLlmMapper(LlmClient client, EnvConfig config, LlmPricingPolicy pricingPolicy) {
        this.client = client;
        this.config = config;
        this.pricingPolicy = pricingPolicy == null ? LlmPricingPolicy.FREE : pricingPolicy;
        this.objectMapper = new ObjectMapper();
    }

    public MappingReport mapAll(
            boolean dryRun,
            AnalysisRequest request,
            FrameworkAnalyzer framework,
            SourceIndex sourceIndex,
            IrIndex irIndex,
            ProgressListener listener
    ) {
        double minConfidence = config.getDouble("LLM_MIN_CONFIDENCE", 0.70);
        double temperature = config.getDouble("LLM_TEMPERATURE", 0.0);
        int maxTokens = config.getInt("LLM_MAX_COMPLETION_TOKENS", 16384);
        int varsPerBatch = Math.max(5, config.getInt("LLM_VARS_PER_BATCH", 30));
        int maxIrChars = config.getInt("LLM_MAX_IR_CHARS", 24_000);
        int concurrency = Math.max(1, config.getInt("LLM_CONCURRENCY", 4));
        int feedbackRetries = Math.max(0, config.getInt("LLM_FEEDBACK_RETRIES", 2));

        SourceSnippetReader snippetReader = new SourceSnippetReader(request.sourceDir());
        String sysPrompt = FullMethodPrompt.systemPrompt(framework.descriptor().id(), framework.irPromptGuide());

        List<String> missingSource = new ArrayList<>();
        List<String> syntheticMethods = new ArrayList<>();
        List<DiagnosticError> allErrors = new ArrayList<>();
        allErrors.addAll(sourceIndex.errors());
        allErrors.addAll(irIndex.errors());

        List<FullWorkItem> workItems = new ArrayList<>();
        for (Map.Entry<MethodKey, IrMethod> entry : irIndex.reachableMethods().entrySet()) {
            MethodKey mKey = entry.getKey();
            IrMethod irMethod = entry.getValue();
            Optional<SourceMethod> maybeSource = sourceIndex.find(mKey);
            if (maybeSource.isEmpty()) {
                if (irMethod.syntheticMethod() || SyntheticTempClassifier.isSyntheticMethod(mKey)) {
                    syntheticMethods.add(mKey.signature());
                } else {
                    missingSource.add(mKey.signature());
                }
                continue;
            }
            if (!irMethod.variables().isEmpty()) {
                workItems.add(new FullWorkItem(mKey, maybeSource.get(), irMethod));
            }
        }

        missingSource.sort(String::compareTo);
        syntheticMethods.sort(String::compareTo);

        Map<MethodKey, List<MappingEntry>> mappedByMethod = new LinkedHashMap<>();
        Map<String, List<UnresolvedEntry>> unresolvedBySig = new LinkedHashMap<>();
        Map<String, List<UnresolvedEntry>> syntheticBySig = new LinkedHashMap<>();
        Map<String, List<LlmStats.ProvenanceEntry>> provenanceByMethod = new LinkedHashMap<>();

        if (dryRun || workItems.isEmpty()) {
            LlmStats dryStats = new LlmStats(
                    client.providerId(), client.modelId(), workItems.size(), 0, 0, 0, 0, 0L,
                    0, 0, 0, List.of(), Map.of()
            );
            return HybridResolver.rebuildReport(
                    irIndex, mappedByMethod, unresolvedBySig, syntheticBySig,
                    missingSource, syntheticMethods, allErrors, MappingMode.LLM, dryStats, listener
            );
        }

        int apiCalls = 0;
        int cacheHits = 0;
        int promptTokens = 0;
        int cachedPromptTokens = 0;
        int completionTokens = 0;
        long totalLatencyMs = 0L;
        DoubleAdder runningCostUsd = new DoubleAdder();
        int acceptedCount = 0;
        int rejectedCount = 0;
        List<LlmStats.RejectedSuggestion> rejectedList = new ArrayList<>();
        List<LlmStats.MethodCostEntry> methodCosts = new ArrayList<>();

        ExecutorService pool = Executors.newFixedThreadPool(Math.min(concurrency, Math.max(1, workItems.size())));
        try {
            List<Callable<FullMethodOutcome>> tasks = new ArrayList<>(workItems.size());
            for (FullWorkItem item : workItems) {
                tasks.add(() -> processMethodFull(
                        item, framework, sysPrompt, snippetReader,
                        minConfidence, temperature, maxTokens, maxIrChars, feedbackRetries, varsPerBatch,
                        runningCostUsd, listener
                ));
            }
            List<Future<FullMethodOutcome>> futures = pool.invokeAll(tasks);
            for (Future<FullMethodOutcome> fut : futures) {
                FullMethodOutcome out = fut.get();
                apiCalls += out.apiCalls();
                cacheHits += out.cacheHits();
                promptTokens += out.promptTokens();
                cachedPromptTokens += out.cachedPromptTokens();
                completionTokens += out.completionTokens();
                totalLatencyMs += out.latencyMillis();
                methodCosts.add(new LlmStats.MethodCostEntry(
                        out.item().methodKey().signature(),
                        out.apiCalls(),
                        out.cacheHits(),
                        out.promptTokens(),
                        out.cachedPromptTokens(),
                        out.completionTokens(),
                        LlmCostEstimator.roundUsd(out.costUsd()),
                        out.latencyMillis()
                ));
                if (out.error() != null) {
                    allErrors.add(out.error());
                    continue;
                }
                acceptedCount += out.entries().size();
                rejectedCount += out.rejected().size();
                rejectedList.addAll(out.rejected());

                MethodKey mKey = out.item().methodKey();
                mappedByMethod.put(mKey, out.entries());
                unresolvedBySig.put(mKey.signature(), out.unmapped());
                syntheticBySig.put(mKey.signature(), out.synthetic());
                provenanceByMethod.put(mKey.signature(), out.provenance());
            }
        } catch (Exception ex) {
            allErrors.add(new DiagnosticError("llm-full", request.mainClass(), "Full LLM execution error: " + ex.getMessage()));
        } finally {
            pool.shutdownNow();
        }

        methodCosts.sort(Comparator.comparingDouble(LlmStats.MethodCostEntry::estimatedCostUsd).reversed()
                .thenComparing(LlmStats.MethodCostEntry::methodSignature));
        double costUsd = LlmCostEstimator.roundUsd(runningCostUsd.sum());
        LlmStats stats = new LlmStats(
                client.providerId(), client.modelId(), workItems.size(), apiCalls, cacheHits,
                promptTokens, cachedPromptTokens, completionTokens, costUsd, totalLatencyMs,
                acceptedCount, rejectedCount, 0, rejectedList, provenanceByMethod,
                methodCosts
        );

        return HybridResolver.rebuildReport(
                irIndex, mappedByMethod, unresolvedBySig, syntheticBySig,
                missingSource, syntheticMethods, allErrors, MappingMode.LLM, stats, listener
        );
    }

    private FullMethodOutcome processMethodFull(
            FullWorkItem item,
            FrameworkAnalyzer framework,
            String sysPrompt,
            SourceSnippetReader snippetReader,
            double minConfidence,
            double temperature,
            int maxTokens,
            int maxIrChars,
            int feedbackRetries,
            int varsPerBatch,
            DoubleAdder runningCostUsd,
            ProgressListener listener
    ) {
        String frameworkId = framework.descriptor().id();
        int apiCalls = 0;
        int cacheHits = 0;
        int promptTokens = 0;
        int cachedPromptTokens = 0;
        int completionTokens = 0;
        double methodCostUsd = 0.0;
        long totalLatencyMs = 0L;
        try {
            String snippet = snippetReader.readMethodSnippet(item.sourceMethod(), Set.of());
            Set<String> snippetTokens = LlmSanityChecker.tokenizeIdentifiers(snippet);

            List<MappingEntry> entries = new ArrayList<>();
            List<UnresolvedEntry> unmapped = new ArrayList<>();
            List<UnresolvedEntry> synthetic = new ArrayList<>();
            List<LlmStats.RejectedSuggestion> rejected = new ArrayList<>();
            List<LlmStats.ProvenanceEntry> provenance = new ArrayList<>();
            Set<String> handledIrVars = new HashSet<>();
            Map<String, String> explicitUnmappedReasons = new HashMap<>();

            // split large methods into bounded variable batches so responses never truncate
            List<IrVariable> allVars = item.irMethod().variables();
            for (int start = 0; start < allVars.size(); start += varsPerBatch) {
                List<IrVariable> remainingBatchVars = new ArrayList<>(
                        allVars.subList(start, Math.min(allVars.size(), start + varsPerBatch))
                );
                Map<String, List<String>> priorFailuresByIr = new LinkedHashMap<>();
                String feedbackBlock = "";

                // 1 initial call + up to feedbackRetries (default 2 = max 3 calls) querying ONLY remaining failed/omitted vars
                for (int attempt = 0; attempt <= feedbackRetries && !remainingBatchVars.isEmpty(); attempt++) {
                    String batchPrompt = FullMethodPrompt.userPrompt(
                            item.sourceMethod(), item.irMethod(), remainingBatchVars, snippetReader, maxIrChars
                    ) + feedbackBlock;

                    LlmRequest req = new LlmRequest(
                            sysPrompt,
                            batchPrompt,
                            FullMethodSchema.SCHEMA_NAME,
                            FullMethodSchema.JSON_SCHEMA,
                            temperature,
                            maxTokens,
                            "llm:" + frameworkId + ":" + item.methodKey().signature() + ":b" + start + ":attempt" + attempt
                    );

                    FullMethodSchema.FullMethodResponse parsed;
                    try {
                        LlmResponse resp = client.completeJson(req);
                        if (resp.fromCache()) {
                            cacheHits++;
                        } else {
                            apiCalls++;
                        }
                        promptTokens += resp.promptTokens();
                        cachedPromptTokens += resp.cachedPromptTokens();
                        completionTokens += resp.completionTokens();
                        totalLatencyMs += resp.latencyMillis();
                        double callCost = resp.fromCache() ? 0.0
                                : pricingPolicy.estimateCallCostUsd(resp.promptTokens(), resp.cachedPromptTokens(), resp.completionTokens());
                        methodCostUsd += callCost;
                        runningCostUsd.add(callCost);
                        listener.onLlmAttempt(item.methodKey(), attempt + 1, feedbackRetries + 1,
                                remainingBatchVars.size(), resp.fromCache(), resp.latencyMillis(),
                                callCost, runningCostUsd.sum());

                        parsed = objectMapper.readValue(resp.rawJson(), FullMethodSchema.FullMethodResponse.class);
                    } catch (Exception callOrParseEx) {
                        boolean isFatalOrInterrupted = Thread.currentThread().isInterrupted()
                                || (callOrParseEx.getMessage() != null && callOrParseEx.getMessage().contains("non-retryable HTTP"));
                        if (!isFatalOrInterrupted && attempt < feedbackRetries) {
                            listener.onLlmRetry(item.methodKey(), attempt + 2, feedbackRetries + 1, remainingBatchVars.size());
                            feedbackBlock = feedbackBlock
                                    + "\n### Previous Attempt Failed to Parse or Truncated\n"
                                    + "Error: " + callOrParseEx.getMessage() + "\n"
                                    + "Return concise JSON entries for all " + remainingBatchVars.size() + " listed variables.\n";
                            continue;
                        }
                        throw callOrParseEx;
                    }

                    Map<String, IrVariable> activeBatchByIr = new LinkedHashMap<>();
                    for (IrVariable bv : remainingBatchVars) {
                        activeBatchByIr.put(bv.name(), bv);
                    }
                    Set<String> seenInAttempt = new HashSet<>();
                    List<IrVariable> retryVars = new ArrayList<>();
                    List<LlmStats.RejectedSuggestion> attemptRejections = new ArrayList<>();
                    StringBuilder nextFeedback = new StringBuilder();

                    if (parsed != null && parsed.mappings() != null) {
                        for (FullMethodSchema.VariableItem vi : parsed.mappings()) {
                            if (vi.irVariable() == null) {
                                continue;
                            }
                            String irName = vi.irVariable().trim();
                            if (!seenInAttempt.add(irName)) {
                                continue;
                            }
                            if (!activeBatchByIr.containsKey(irName) || handledIrVars.contains(irName)) {
                                continue;
                            }
                            IrVariable irVar = activeBatchByIr.get(irName);
                            int fallbackLine = irVar.firstLine() > 0 ? irVar.firstLine() : item.sourceMethod().startLine();
                            int effectiveLine = vi.line() > 0 ? vi.line() : fallbackLine;

                            if ("UNMAPPED".equalsIgnoreCase(vi.status())) {
                                explicitUnmappedReasons.put(irName, "LLM abstained (UNMAPPED)");
                                continue;
                            }

                            if ("SYNTHETIC".equalsIgnoreCase(vi.status())) {
                                Optional<String> synthError = LlmSanityChecker.validateFullSyntheticClaim(
                                        item.sourceMethod(), item.irMethod(), irVar, effectiveLine
                                );
                                if (synthError.isEmpty()) {
                                    handledIrVars.add(irName);
                                    synthetic.add(new UnresolvedEntry(
                                            item.methodKey().signature(), irName, effectiveLine,
                                            "SYNTHETIC", "LLM classified as synthetic",
                                            List.of(), List.of("LLM_FULL")
                                    ));
                                    listener.onLlmCheck(item.methodKey(), attempt + 1, irName, "SYNTHETIC", true, vi.reason());
                                } else {
                                    LlmStats.RejectedSuggestion rej = new LlmStats.RejectedSuggestion(
                                            item.methodKey().signature(), irName, "SYNTHETIC", effectiveLine, synthError.get()
                                    );
                                    attemptRejections.add(rej);
                                    listener.onLlmCheck(item.methodKey(), attempt + 1, irName, "SYNTHETIC", false, synthError.get());
                                    if (attempt < feedbackRetries) {
                                        retryVars.add(irVar);
                                        priorFailuresByIr.computeIfAbsent(irName, k -> new ArrayList<>())
                                                .add("try " + (attempt + 1) + " (previous `SYNTHETIC`): " + synthError.get());
                                    }
                                }
                                continue;
                            }

                            if ("MAPPED".equalsIgnoreCase(vi.status())) {
                                LlmSanityChecker.ValidationResult val = framework.isSyntheticConstantHolder(irName)
                                        ? LlmSanityChecker.ValidationResult.reject("synthetic constant holder '" + irName + "' cannot be mapped")
                                        : LlmSanityChecker.validateFullProposal(
                                                item.sourceMethod(), item.irMethod(), snippetTokens,
                                                irName, vi.srcVariable(), effectiveLine,
                                                vi.confidence(), minConfidence, handledIrVars
                                        );
                                if (val.valid()) {
                                    handledIrVars.add(irName);
                                    entries.add(new MappingEntry(irName, val.normalizedTarget(), effectiveLine));
                                    provenance.add(new LlmStats.ProvenanceEntry(
                                            irName, val.normalizedTarget(), effectiveLine,
                                            "llm-full", vi.confidence(), vi.reason()
                                    ));
                                    listener.onLlmCheck(item.methodKey(), attempt + 1, irName, val.normalizedTarget(),
                                            true, String.format("MAPPED, L%d, c=%.2f", effectiveLine, vi.confidence()));
                                } else {
                                    LlmStats.RejectedSuggestion rej = new LlmStats.RejectedSuggestion(
                                            item.methodKey().signature(), irName,
                                            String.valueOf(vi.srcVariable()), effectiveLine, val.rejectionReason()
                                    );
                                    attemptRejections.add(rej);
                                    listener.onLlmCheck(item.methodKey(), attempt + 1,
                                            irName, String.valueOf(vi.srcVariable()), false, val.rejectionReason());
                                    if (attempt < feedbackRetries) {
                                        retryVars.add(irVar);
                                        priorFailuresByIr.computeIfAbsent(irName, k -> new ArrayList<>())
                                                .add("try " + (attempt + 1) + " (previous `" + vi.srcVariable() + "`, line " + effectiveLine + "): " + val.rejectionReason());
                                    }
                                }
                            }
                        }
                    }

                    // retry omitted variables before the last attempt; log final-attempt omissions as rejections
                    for (IrVariable bv : remainingBatchVars) {
                        if (!seenInAttempt.contains(bv.name()) && !handledIrVars.contains(bv.name())) {
                            if (attempt < feedbackRetries) {
                                retryVars.add(bv);
                                priorFailuresByIr.computeIfAbsent(bv.name(), k -> new ArrayList<>())
                                        .add("try " + (attempt + 1) + ": omitted from JSON response; you MUST classify it.");
                            } else {
                                int missLine = bv.firstLine() > 0 ? bv.firstLine() : item.sourceMethod().startLine();
                                attemptRejections.add(new LlmStats.RejectedSuggestion(
                                        item.methodKey().signature(), bv.name(), "<omitted>",
                                        missLine, "omitted from final JSON response"
                                ));
                            }
                        }
                    }

                    if (retryVars.isEmpty() || attempt == feedbackRetries) {
                        rejected.addAll(attemptRejections);
                        break;
                    }
                    for (IrVariable rv : retryVars) {
                        List<String> history = priorFailuresByIr.get(rv.name());
                        if (history != null && !history.isEmpty()) {
                            nextFeedback.append("- `").append(rv.name()).append("`: ")
                                    .append(String.join(" | ", history)).append("\n");
                        }
                    }
                    listener.onLlmRetry(item.methodKey(), attempt + 2, feedbackRetries + 1, retryVars.size());
                    remainingBatchVars = retryVars;
                    feedbackBlock = "\n### Previous Attempt Validation Failures (FIX ONLY THESE)\n"
                            + "Return corrected classification entries for the listed variables below:\n"
                            + nextFeedback;
                }
            }

            // any IR variable not cleanly mapped or marked synthetic by the LLM is recorded as UNMAPPED (or SYNTHETIC if obvious)
            for (IrVariable v : item.irMethod().variables()) {
                if (handledIrVars.contains(v.name())) {
                    continue;
                }
                int line = v.firstLine() > 0 ? v.firstLine() : item.sourceMethod().startLine();
                Optional<String> detSynth = SyntheticTempClassifier.classifyVariable(
                        item.sourceMethod(), item.irMethod(), v, line, framework::isSyntheticConstantHolder
                );
                if (detSynth.isPresent()) {
                    synthetic.add(new UnresolvedEntry(
                            item.methodKey().signature(), v.name(), line,
                            "SYNTHETIC", detSynth.get(), List.of(), List.of("LLM_FULL")
                    ));
                } else {
                    String reason = explicitUnmappedReasons.getOrDefault(v.name(), "unresolved or rejected in full LLM mode");
                    unmapped.add(new UnresolvedEntry(
                            item.methodKey().signature(), v.name(), line,
                            "UNMAPPED", reason, List.of(), List.of("LLM_FULL")
                    ));
                }
            }

            entries.sort(MappingEntry::compareTo);
            return new FullMethodOutcome(
                    item, apiCalls, cacheHits, promptTokens, cachedPromptTokens, completionTokens,
                    methodCostUsd, totalLatencyMs, entries, unmapped, synthetic, rejected, provenance, null
            );
        } catch (Exception ex) {
            return new FullMethodOutcome(
                    item, apiCalls, cacheHits, promptTokens, cachedPromptTokens, completionTokens,
                    methodCostUsd, totalLatencyMs, List.of(), List.of(), List.of(), List.of(), List.of(),
                    new DiagnosticError("llm-full", item.methodKey().signature(), ex.getMessage())
            );
        }
    }

    private record FullWorkItem(MethodKey methodKey, SourceMethod sourceMethod, IrMethod irMethod) {
    }

    private record FullMethodOutcome(
            FullWorkItem item,
            int apiCalls,
            int cacheHits,
            int promptTokens,
            int cachedPromptTokens,
            int completionTokens,
            double costUsd,
            long latencyMillis,
            List<MappingEntry> entries,
            List<UnresolvedEntry> unmapped,
            List<UnresolvedEntry> synthetic,
            List<LlmStats.RejectedSuggestion> rejected,
            List<LlmStats.ProvenanceEntry> provenance,
            DiagnosticError error
    ) {
    }
}
