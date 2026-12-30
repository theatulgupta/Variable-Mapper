package com.mapper.llm.hybrid;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mapper.core.matching.LlmSanityChecker;
import com.mapper.core.matching.VariableMatcher;
import com.mapper.core.model.AnalysisRequest;
import com.mapper.core.model.DiagnosticError;
import com.mapper.core.model.IrIndex;
import com.mapper.core.model.IrMethod;
import com.mapper.core.model.IrStmt;
import com.mapper.core.model.LlmRequest;
import com.mapper.core.model.LlmResponse;
import com.mapper.core.model.LlmStats;
import com.mapper.core.model.MappingEntry;
import com.mapper.core.model.MappingMode;
import com.mapper.core.model.MappingReport;
import com.mapper.core.model.MethodKey;
import com.mapper.core.model.SourceExpr;
import com.mapper.core.model.SourceIndex;
import com.mapper.core.model.SourceMethod;
import com.mapper.core.model.SourceStmt;
import com.mapper.core.model.SourceVariable;
import com.mapper.core.model.UnresolvedEntry;
import com.mapper.core.pipeline.ProgressListener;
import com.mapper.core.spi.FrameworkAnalyzer;
import com.mapper.core.spi.LlmClient;
import com.mapper.core.spi.LlmPricingPolicy;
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
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.DoubleAdder;

// executes hybrid mode: deterministic first, bounded LLM tie-breaking on AMBIGUOUS vars, then deterministic cascade re-run
public final class HybridResolver {

    private final LlmClient client;
    private final EnvConfig config;
    private final LlmPricingPolicy pricingPolicy;
    private final ObjectMapper objectMapper;

    public HybridResolver(LlmClient client, EnvConfig config) {
        this(client, config, LlmCostEstimator.fromEnv(config, client.modelId()));
    }

    public HybridResolver(LlmClient client, EnvConfig config, LlmPricingPolicy pricingPolicy) {
        this.client = client;
        this.config = config;
        this.pricingPolicy = pricingPolicy == null ? LlmPricingPolicy.FREE : pricingPolicy;
        this.objectMapper = new ObjectMapper();
    }

    public MappingReport resolve(
            boolean dryRun,
            AnalysisRequest request,
            FrameworkAnalyzer framework,
            SourceIndex sourceIndex,
            IrIndex irIndex,
            VariableMatcher matcher,
            ProgressListener listener
    ) {
        // Phase 1: run the full deterministic matcher first
        MappingReport detReport = matcher.match(sourceIndex, irIndex, ProgressListener.NOOP, framework::isSyntheticConstantHolder);

        double minConfidence = config.getDouble("LLM_MIN_CONFIDENCE", 0.70);
        double temperature = config.getDouble("LLM_TEMPERATURE", 0.0);
        int maxTokens = config.getInt("LLM_MAX_COMPLETION_TOKENS", 16384);
        int maxIrChars = config.getInt("LLM_MAX_IR_CHARS", 24_000);
        int concurrency = Math.max(1, config.getInt("LLM_CONCURRENCY", 4));
        int feedbackRetries = Math.max(0, config.getInt("LLM_FEEDBACK_RETRIES", 2));

        // group unresolved entries by method signature
        Map<String, List<UnresolvedEntry>> unresolvedBySig = new LinkedHashMap<>();
        for (UnresolvedEntry u : detReport.unmappedVariables()) {
            unresolvedBySig.computeIfAbsent(u.methodSignature(), k -> new ArrayList<>()).add(u);
        }

        SourceSnippetReader snippetReader = new SourceSnippetReader(request.sourceDir());
        String sysPrompt = HybridPrompt.systemPrompt(framework.descriptor().id(), framework.irPromptGuide());

        Map<MethodKey, List<MappingEntry>> finalMappedByMethod = new LinkedHashMap<>(detReport.mappedByMethod());
        Map<String, List<UnresolvedEntry>> finalUnresolvedBySig = new LinkedHashMap<>(unresolvedBySig);
        Map<String, List<UnresolvedEntry>> finalSyntheticBySig = new LinkedHashMap<>();
        for (UnresolvedEntry s : detReport.syntheticVariables()) {
            finalSyntheticBySig.computeIfAbsent(s.methodSignature(), k -> new ArrayList<>()).add(s);
        }

        Map<String, List<LlmStats.ProvenanceEntry>> provenanceByMethod = new LinkedHashMap<>();
        // record baseline deterministic provenance
        detReport.mappedByMethod().forEach((mKey, entries) -> {
            List<LlmStats.ProvenanceEntry> pList = new ArrayList<>(entries.size());
            for (MappingEntry e : entries) {
                pList.add(new LlmStats.ProvenanceEntry(e.irVariable(), e.srcVariable(), e.line(), "deterministic", 1.0, "deterministic rule"));
            }
            provenanceByMethod.put(mKey.signature(), pList);
        });

        List<MethodWorkItem> workItems = new ArrayList<>();
        for (Map.Entry<MethodKey, IrMethod> entry : irIndex.reachableMethods().entrySet()) {
            MethodKey mKey = entry.getKey();
            IrMethod irMethod = entry.getValue();
            Optional<SourceMethod> maybeSource = sourceIndex.find(mKey);
            if (maybeSource.isEmpty()) {
                continue;
            }
            SourceMethod sourceMethod = maybeSource.get();
            List<UnresolvedEntry> methodUnresolved = unresolvedBySig.getOrDefault(mKey.signature(), List.of());
            List<UnresolvedEntry> targets = selectHybridTargets(sourceMethod, methodUnresolved);
            if (!targets.isEmpty()) {
                List<MappingEntry> locked = detReport.mappedByMethod().getOrDefault(mKey, List.of());
                workItems.add(new MethodWorkItem(mKey, sourceMethod, irMethod, locked, methodUnresolved, targets));
            }
        }

        if (dryRun || workItems.isEmpty()) {
            LlmStats dryStats = new LlmStats(
                    client.providerId(), client.modelId(), workItems.size(), 0, 0, 0, 0, 0L,
                    0, 0, 0, List.of(), provenanceByMethod
            );
            return rebuildReport(
                    irIndex, finalMappedByMethod, finalUnresolvedBySig, finalSyntheticBySig,
                    detReport.missingSourceMethods(), detReport.syntheticMethods(), detReport.errors(),
                    MappingMode.HYBRID, dryStats, listener
            );
        }

        int methodsQueried = workItems.size();
        int apiCalls = 0;
        int cacheHits = 0;
        int promptTokens = 0;
        int cachedPromptTokens = 0;
        int completionTokens = 0;
        long totalLatencyMs = 0L;
        DoubleAdder runningCostUsd = new DoubleAdder();
        int acceptedCount = 0;
        int rejectedCount = 0;
        int cascadeUnlockedTotal = 0;
        List<LlmStats.RejectedSuggestion> rejectedList = new ArrayList<>();
        List<LlmStats.MethodCostEntry> methodCosts = new ArrayList<>();
        List<DiagnosticError> allErrors = new ArrayList<>(detReport.errors());

        ExecutorService pool = Executors.newFixedThreadPool(Math.min(concurrency, Math.max(1, workItems.size())));
        try {
            List<Callable<MethodResolutionOutcome>> tasks = new ArrayList<>(workItems.size());
            for (MethodWorkItem item : workItems) {
                tasks.add(() -> processMethodHybrid(
                        item, framework, sysPrompt, snippetReader,
                        matcher, minConfidence, temperature, maxTokens, maxIrChars, feedbackRetries,
                        runningCostUsd, listener
                ));
            }
            List<Future<MethodResolutionOutcome>> futures = pool.invokeAll(tasks);
            for (Future<MethodResolutionOutcome> fut : futures) {
                MethodResolutionOutcome out = fut.get();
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
                acceptedCount += out.acceptedCount();
                rejectedCount += out.rejected().size();
                cascadeUnlockedTotal += out.cascadeUnlocked();
                rejectedList.addAll(out.rejected());

                if (out.updatedResult() != null) {
                    MethodKey mKey = out.item().methodKey();
                    finalMappedByMethod.put(mKey, out.updatedResult().entries());
                    finalUnresolvedBySig.put(mKey.signature(), out.updatedResult().unmapped());
                    finalSyntheticBySig.put(mKey.signature(), out.updatedResult().synthetic());
                    provenanceByMethod.put(mKey.signature(), out.provenance());
                }
            }
        } catch (Exception ex) {
            allErrors.add(new DiagnosticError("llm-hybrid", request.mainClass(), "Hybrid execution error: " + ex.getMessage()));
        } finally {
            pool.shutdownNow();
        }

        methodCosts.sort(Comparator.comparingDouble(LlmStats.MethodCostEntry::estimatedCostUsd).reversed()
                .thenComparing(LlmStats.MethodCostEntry::methodSignature));
        double totalCostUsd = LlmCostEstimator.roundUsd(runningCostUsd.sum());
        LlmStats stats = new LlmStats(
                client.providerId(), client.modelId(), methodsQueried, apiCalls, cacheHits,
                promptTokens, cachedPromptTokens, completionTokens, totalCostUsd, totalLatencyMs,
                acceptedCount, rejectedCount, cascadeUnlockedTotal, rejectedList, provenanceByMethod,
                methodCosts
        );

        return rebuildReport(
                irIndex, finalMappedByMethod, finalUnresolvedBySig, finalSyntheticBySig,
                detReport.missingSourceMethods(), detReport.syntheticMethods(), allErrors,
                MappingMode.HYBRID, stats, listener
        );
    }

    // selects every ambiguous tie and root unmapped variable that deterministic rules could not resolve
    private List<UnresolvedEntry> selectHybridTargets(
            SourceMethod sourceMethod,
            List<UnresolvedEntry> methodUnresolved
    ) {
        List<UnresolvedEntry> targets = new ArrayList<>();
        for (UnresolvedEntry u : methodUnresolved) {
            if ("AMBIGUOUS".equals(u.status()) && u.candidates().size() >= 2) {
                targets.add(u);
            } else if ("UNMAPPED".equals(u.status())
                    && (u.reason() == null || !u.reason().contains("not mapped yet"))) {
                // build a bounded candidate list of in-scope variables and expressions on the same line
                List<String> lineCands = new ArrayList<>();
                for (SourceVariable v : sourceMethod.variables()) {
                    if (v.inScopeAt(u.line())) {
                        lineCands.add(v.name());
                    }
                }
                for (SourceExpr e : sourceMethod.expressionsAt(u.line())) {
                    lineCands.add(e.text());
                }
                List<String> distinct = lineCands.stream().distinct().sorted().toList();
                if (!distinct.isEmpty()) {
                    targets.add(new UnresolvedEntry(
                            u.methodSignature(), u.irVariable(), u.line(),
                            u.status(), u.reason(), distinct, u.rulesTried()
                    ));
                }
            }
        }
        return targets;
    }

    private MethodResolutionOutcome processMethodHybrid(
            MethodWorkItem item,
            FrameworkAnalyzer framework,
            String sysPrompt,
            SourceSnippetReader snippetReader,
            VariableMatcher matcher,
            double minConfidence,
            double temperature,
            int maxTokens,
            int maxIrChars,
            int feedbackRetries,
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

            Map<String, String> lockedMap = new TreeMap<>();
            for (MappingEntry m : item.lockedMappings()) {
                lockedMap.put(m.irVariable(), m.srcVariable());
            }

            // count how many times each LHS candidate variable is assigned on each source line
            Map<String, Integer> maxCandidateClaimsByLineKey = computeMaxCandidateClaimsByLine(item.sourceMethod());
            Map<String, Integer> claimedCandidatesByLineKey = new HashMap<>();

            Map<String, HybridSchema.ResolutionItem> acceptedItems = new LinkedHashMap<>();
            List<LlmStats.RejectedSuggestion> rejected = new ArrayList<>();
            List<UnresolvedEntry> remainingTargets = new ArrayList<>(item.targets());
            Map<String, List<String>> priorFailuresByIr = new LinkedHashMap<>();
            String feedbackBlock = "";

            // 1 initial call + up to feedbackRetries (default 2 = max 3 calls) with exact sanity-check feedback
            for (int attempt = 0; attempt <= feedbackRetries && !remainingTargets.isEmpty(); attempt++) {
                // include accepted picks from earlier attempts so retries see the full locked context
                List<MappingEntry> contextLocked = item.lockedMappings();
                if (!acceptedItems.isEmpty()) {
                    contextLocked = new ArrayList<>(item.lockedMappings());
                    for (Map.Entry<String, HybridSchema.ResolutionItem> acc : acceptedItems.entrySet()) {
                        int accLine = item.irMethod().defsOf(acc.getKey()).stream()
                                .mapToInt(IrStmt::line).filter(l -> l > 0).findFirst()
                                .orElse(item.sourceMethod().startLine());
                        contextLocked.add(new MappingEntry(acc.getKey(), acc.getValue().target(), accLine));
                    }
                }
                String usrPrompt = HybridPrompt.userPrompt(
                        item.sourceMethod(), item.irMethod(), contextLocked,
                        remainingTargets, snippetReader, maxIrChars
                ) + feedbackBlock;
                LlmRequest req = new LlmRequest(
                        sysPrompt,
                        usrPrompt,
                        HybridSchema.SCHEMA_NAME,
                        HybridSchema.JSON_SCHEMA,
                        temperature,
                        maxTokens,
                        "hybrid:" + frameworkId + ":" + item.methodKey().signature() + ":attempt" + attempt
                );

                HybridSchema.HybridBatchResponse batch;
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
                            remainingTargets.size(), resp.fromCache(), resp.latencyMillis(),
                            callCost, runningCostUsd.sum());

                    batch = objectMapper.readValue(resp.rawJson(), HybridSchema.HybridBatchResponse.class);
                } catch (Exception callOrParseEx) {
                    boolean isFatalOrInterrupted = Thread.currentThread().isInterrupted()
                            || (callOrParseEx.getMessage() != null && callOrParseEx.getMessage().contains("non-retryable HTTP"));
                    if (!isFatalOrInterrupted && attempt < feedbackRetries) {
                        listener.onLlmRetry(item.methodKey(), attempt + 2, feedbackRetries + 1, remainingTargets.size());
                        feedbackBlock = feedbackBlock
                                + "\n### Previous Attempt Failed to Parse or Truncated\n"
                                + "Error: " + callOrParseEx.getMessage() + "\n"
                                + "Return valid, concise JSON for all " + remainingTargets.size() + " target variables.\n";
                        continue;
                    }
                    throw callOrParseEx;
                }

                Map<String, UnresolvedEntry> activeByIr = new LinkedHashMap<>();
                for (UnresolvedEntry t : remainingTargets) {
                    activeByIr.put(t.irVariable(), t);
                }
                Set<String> seenInAttempt = new HashSet<>();
                List<UnresolvedEntry> retryTargets = new ArrayList<>();
                StringBuilder nextFeedback = new StringBuilder();
                List<LlmStats.RejectedSuggestion> attemptRejections = new ArrayList<>();

                if (batch != null && batch.resolutions() != null) {
                    for (HybridSchema.ResolutionItem res : batch.resolutions()) {
                        if (res.irVariable() == null || res.irVariable().isBlank()) {
                            continue;
                        }
                        String irName = res.irVariable().trim();
                        if (!seenInAttempt.add(irName)) {
                            continue;
                        }
                        String kind = res.resolutionKind() == null ? "UNRESOLVED" : res.resolutionKind().trim().toUpperCase();
                        LlmSanityChecker.ValidationResult val;
                        if (framework.isSyntheticConstantHolder(irName)) {
                            val = LlmSanityChecker.ValidationResult.reject("synthetic constant holder '" + irName + "' cannot be mapped");
                        } else if ("EXPRESSION".equals(kind)) {
                            val = LlmSanityChecker.validateHybridExpression(
                                    item.sourceMethod(), item.irMethod(), snippetTokens,
                                    irName, res.target(), res.confidence(),
                                    minConfidence, activeByIr, lockedMap
                            );
                        } else if ("CANDIDATE".equals(kind)) {
                            val = LlmSanityChecker.validateHybridPick(
                                    item.sourceMethod(), item.irMethod(),
                                    irName, res.target(), res.confidence(),
                                    minConfidence, activeByIr, lockedMap
                            );
                            if (val.valid()) {
                                UnresolvedEntry activeTarget = activeByIr.get(irName);
                                if (activeTarget != null) {
                                    int line = activeTarget.line();
                                    String lineCandKey = line + "|" + val.normalizedTarget();
                                    int maxAllowed = maxCandidateClaimsByLineKey.getOrDefault(lineCandKey, 1);
                                    int alreadyClaimed = claimedCandidatesByLineKey.getOrDefault(lineCandKey, 0);
                                    if (alreadyClaimed >= maxAllowed) {
                                        val = LlmSanityChecker.ValidationResult.reject("candidate '" + val.normalizedTarget()
                                                + "' on line " + line + " was already claimed by another IR variable; pick the other distinct candidate or EXPRESSION");
                                    }
                                }
                            }
                        } else {
                            val = LlmSanityChecker.ValidationResult.reject("LLM abstained (UNRESOLVED)");
                        }

                        if (val.valid()) {
                            if ("CANDIDATE".equals(kind)) {
                                UnresolvedEntry activeTarget = activeByIr.get(irName);
                                if (activeTarget != null) {
                                    int line = activeTarget.line();
                                    claimedCandidatesByLineKey.merge(line + "|" + val.normalizedTarget(), 1, (a, b) -> (a == null ? 0 : a) + (b == null ? 0 : b));
                                }
                            }
                            acceptedItems.put(irName, new HybridSchema.ResolutionItem(
                                    irName, kind, val.normalizedTarget(), res.confidence(), res.reason()
                            ));
                            listener.onLlmCheck(item.methodKey(), attempt + 1, irName,
                                    val.normalizedTarget(), true,
                                    String.format("%s, c=%.2f", kind, res.confidence()));
                        } else {
                            int line = activeByIr.containsKey(irName) ? activeByIr.get(irName).line() : -1;
                            LlmStats.RejectedSuggestion rej = new LlmStats.RejectedSuggestion(
                                    item.methodKey().signature(),
                                    irName,
                                    String.valueOf(res.target()),
                                    line,
                                    val.rejectionReason()
                            );
                            listener.onLlmCheck(item.methodKey(), attempt + 1,
                                    irName, String.valueOf(res.target()),
                                    false, val.rejectionReason());
                            boolean abstained = "LLM abstained (UNRESOLVED)".equals(val.rejectionReason());
                            if (abstained) {
                                // record non-retryable abstentions right away so retries on other vars never drop them
                                rejected.add(rej);
                            } else {
                                attemptRejections.add(rej);
                                if (attempt < feedbackRetries && activeByIr.containsKey(irName)) {
                                    retryTargets.add(activeByIr.get(irName));
                                    priorFailuresByIr.computeIfAbsent(irName, k -> new ArrayList<>())
                                            .add("try " + (attempt + 1) + " (previous `" + res.target() + "`): " + val.rejectionReason());
                                }
                            }
                        }
                    }
                }

                // retry omitted variables before the last attempt; log final-attempt omissions as rejections
                for (UnresolvedEntry target : remainingTargets) {
                    if (!seenInAttempt.contains(target.irVariable())) {
                        if (attempt < feedbackRetries) {
                            retryTargets.add(target);
                            priorFailuresByIr.computeIfAbsent(target.irVariable(), k -> new ArrayList<>())
                                    .add("try " + (attempt + 1) + ": omitted from JSON response; you MUST include it.");
                        } else {
                            attemptRejections.add(new LlmStats.RejectedSuggestion(
                                    item.methodKey().signature(), target.irVariable(), "<omitted>",
                                    target.line(), "omitted from final JSON response"
                            ));
                        }
                    }
                }

                // only record final rejections once no retry remains for those items
                if (retryTargets.isEmpty() || attempt == feedbackRetries) {
                    rejected.addAll(attemptRejections);
                    break;
                }
                for (UnresolvedEntry rt : retryTargets) {
                    List<String> history = priorFailuresByIr.get(rt.irVariable());
                    if (history != null && !history.isEmpty()) {
                        nextFeedback.append("- `").append(rt.irVariable()).append("`: ")
                                .append(String.join(" | ", history)).append("\n");
                    }
                }
                listener.onLlmRetry(item.methodKey(), attempt + 2, feedbackRetries + 1, retryTargets.size());
                remainingTargets = retryTargets;
                feedbackBlock = "\n### Previous Attempt Validation Failures (FIX ONLY THESE)\n"
                        + "Fix each item below using exact Java source syntax, compatible types, and clean candidate names:\n"
                        + nextFeedback;
            }

            if (acceptedItems.isEmpty()) {
                return new MethodResolutionOutcome(
                        item, apiCalls, cacheHits, promptTokens, cachedPromptTokens, completionTokens,
                        methodCostUsd, totalLatencyMs, 0, 0, rejected, null, List.of(), null
                );
            }

            // Phase 3: seed locked deterministic mappings + validated LLM picks and re-run deterministic fixed-point
            Map<String, String> seeded = new TreeMap<>(lockedMap);
            acceptedItems.forEach((irVar, resItem) -> seeded.put(irVar, resItem.target()));

            VariableMatcher.SingleMethodResult reRun = matcher.matchSingleMethodWithSeeds(
                    item.sourceMethod(), item.irMethod(), seeded, framework::isSyntheticConstantHolder
            );

            // rollback guard: make sure every originally locked deterministic mapping stays unchanged
            Map<String, String> afterMap = new TreeMap<>();
            for (MappingEntry e : reRun.entries()) {
                afterMap.put(e.irVariable(), e.srcVariable());
            }
            boolean poisoned = lockedMap.entrySet().stream()
                    .anyMatch(orig -> !orig.getValue().equals(afterMap.get(orig.getKey())));
            if (poisoned) {
                rejected.add(new LlmStats.RejectedSuggestion(
                        item.methodKey().signature(), "*", "*", item.sourceMethod().startLine(),
                        "rolled back hybrid seeds because re-run contradicted a locked deterministic mapping"
                ));
                return new MethodResolutionOutcome(
                        item, apiCalls, cacheHits, promptTokens, cachedPromptTokens, completionTokens,
                        methodCostUsd, totalLatencyMs, 0, 0, rejected, null, List.of(), null
                );
            }

            int detCountBefore = item.lockedMappings().size();
            int llmCount = acceptedItems.size();
            int totalAfter = reRun.entries().size();
            int cascadeUnlocked = Math.max(0, totalAfter - detCountBefore - llmCount);

            List<LlmStats.ProvenanceEntry> prov = new ArrayList<>(reRun.entries().size());
            for (MappingEntry e : reRun.entries()) {
                if (lockedMap.containsKey(e.irVariable())) {
                    prov.add(new LlmStats.ProvenanceEntry(
                            e.irVariable(), e.srcVariable(), e.line(), "deterministic", 1.0, "deterministic rule"
                    ));
                } else if (acceptedItems.containsKey(e.irVariable())) {
                    HybridSchema.ResolutionItem hi = acceptedItems.get(e.irVariable());
                    String origin = "EXPRESSION".equals(hi.resolutionKind()) ? "llm-hybrid-expr" : "llm-hybrid";
                    prov.add(new LlmStats.ProvenanceEntry(
                            e.irVariable(), e.srcVariable(), e.line(), origin, hi.confidence(), hi.reason()
                    ));
                } else {
                    prov.add(new LlmStats.ProvenanceEntry(
                            e.irVariable(), e.srcVariable(), e.line(), "hybrid-cascade", 1.0,
                            "unlocked deterministically after LLM tie-break"
                    ));
                }
            }

            return new MethodResolutionOutcome(
                    item, apiCalls, cacheHits, promptTokens, cachedPromptTokens, completionTokens,
                    methodCostUsd, totalLatencyMs, llmCount, cascadeUnlocked, rejected, reRun, prov, null
            );
        } catch (Exception ex) {
            return new MethodResolutionOutcome(
                    item, apiCalls, cacheHits, promptTokens, cachedPromptTokens, completionTokens,
                    methodCostUsd, totalLatencyMs, 0, 0, List.of(), null, List.of(),
                    new DiagnosticError("llm-hybrid", item.methodKey().signature(), ex.getMessage())
            );
        }
    }

    private static Map<String, Integer> computeMaxCandidateClaimsByLine(SourceMethod sourceMethod) {
        Map<String, Integer> counts = new HashMap<>();
        for (SourceStmt st : sourceMethod.statements()) {
            if (st.targetVar() != null) {
                counts.merge(st.startLine() + "|" + st.targetVar(), 1, (a, b) -> (a == null ? 0 : a) + (b == null ? 0 : b));
            }
        }
        return counts;
    }

    public static MappingReport rebuildReport(
            IrIndex irIndex,
            Map<MethodKey, List<MappingEntry>> mappedByMethod,
            Map<String, List<UnresolvedEntry>> unresolvedBySig,
            Map<String, List<UnresolvedEntry>> syntheticBySig,
            List<String> missingSource,
            List<String> syntheticMethods,
            List<DiagnosticError> errors,
            MappingMode mode,
            LlmStats llmStats,
            ProgressListener listener
    ) {
        List<UnresolvedEntry> allUnmapped = new ArrayList<>();
        List<UnresolvedEntry> allSynthetic = new ArrayList<>();
        int mappedCount = 0;
        int unmappedCount = 0;
        int ambiguousCount = 0;
        int syntheticCount = 0;

        int totalMethods = irIndex.reachableMethods().size();
        listener.onMatchingStart(totalMethods);
        int idx = 0;

        for (Map.Entry<MethodKey, IrMethod> entry : irIndex.reachableMethods().entrySet()) {
            idx++;
            MethodKey mKey = entry.getKey();
            String sig = mKey.signature();
            List<MappingEntry> mEntries = mappedByMethod.getOrDefault(mKey, List.of());
            List<UnresolvedEntry> uEntries = unresolvedBySig.getOrDefault(sig, List.of());
            List<UnresolvedEntry> sEntries = syntheticBySig.getOrDefault(sig, List.of());

            int mPub = 0;
            int mId = 0;
            for (MappingEntry m : mEntries) {
                if (m.srcVariable().startsWith("this$") || m.srcVariable().startsWith("val$")) {
                    continue;
                }
                if (m.irVariable().equals(m.srcVariable())) {
                    mId++;
                } else {
                    mPub++;
                }
            }
            mappedCount += (mPub + mId);
            syntheticCount += sEntries.size();
            allUnmapped.addAll(uEntries);
            allSynthetic.addAll(sEntries);
            int mUnm = 0;
            int mAmb = 0;
            for (UnresolvedEntry u : uEntries) {
                if ("AMBIGUOUS".equals(u.status())) {
                    ambiguousCount++;
                    mAmb++;
                } else {
                    unmappedCount++;
                    mUnm++;
                }
            }
            listener.onMethodDone(idx, totalMethods, mKey, mPub, mId, sEntries.size(), mUnm, mAmb);
        }

        Comparator<UnresolvedEntry> byLocation = Comparator.comparing(UnresolvedEntry::methodSignature)
                .thenComparingInt(UnresolvedEntry::line)
                .thenComparing(UnresolvedEntry::irVariable);
        allUnmapped.sort(byLocation);
        allSynthetic.sort(byLocation);

        Map<MethodKey, List<MappingEntry>> nonEmptyMapped = new LinkedHashMap<>();
        mappedByMethod.forEach((k, v) -> {
            if (v != null && !v.isEmpty()) {
                nonEmptyMapped.put(k, v);
            }
        });

        return new MappingReport(
                nonEmptyMapped,
                allUnmapped,
                allSynthetic,
                missingSource,
                syntheticMethods,
                errors,
                totalMethods,
                mappedCount,
                unmappedCount,
                syntheticCount,
                ambiguousCount,
                mode,
                llmStats
        );
    }

    private record MethodWorkItem(
            MethodKey methodKey,
            SourceMethod sourceMethod,
            IrMethod irMethod,
            List<MappingEntry> lockedMappings,
            List<UnresolvedEntry> allUnresolved,
            List<UnresolvedEntry> targets
    ) {
    }

    private record MethodResolutionOutcome(
            MethodWorkItem item,
            int apiCalls,
            int cacheHits,
            int promptTokens,
            int cachedPromptTokens,
            int completionTokens,
            double costUsd,
            long latencyMillis,
            int acceptedCount,
            int cascadeUnlocked,
            List<LlmStats.RejectedSuggestion> rejected,
            VariableMatcher.SingleMethodResult updatedResult,
            List<LlmStats.ProvenanceEntry> provenance,
            DiagnosticError error
    ) {
    }
}
