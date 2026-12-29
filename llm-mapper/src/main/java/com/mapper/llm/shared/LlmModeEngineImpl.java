package com.mapper.llm.shared;

import com.mapper.core.matching.VariableMatcher;
import com.mapper.core.model.AnalysisRequest;
import com.mapper.core.model.IrIndex;
import com.mapper.core.model.MappingMode;
import com.mapper.core.model.MappingReport;
import com.mapper.core.model.SourceIndex;
import com.mapper.core.pipeline.ProgressListener;
import com.mapper.core.spi.FrameworkAnalyzer;
import com.mapper.core.spi.LlmClient;
import com.mapper.core.spi.LlmModeEngine;
import com.mapper.llm.full.FullLlmMapper;
import com.mapper.llm.hybrid.HybridResolver;

import java.util.Map;
import java.util.ServiceLoader;
import java.util.TreeMap;

// ServiceLoader implementation of LlmModeEngine that routes hybrid and llm modes to the configured LlmClient
public final class LlmModeEngineImpl implements LlmModeEngine {

    private final EnvConfig config;
    private final LlmClient client;

    public LlmModeEngineImpl() {
        this.config = EnvConfig.load();
        this.client = discoverClient(config);
    }

    public LlmModeEngineImpl(EnvConfig config, LlmClient client) {
        this.config = config;
        this.client = client;
    }

    // rejects missing API settings before any analysis starts when live calls are needed
    @Override
    public void prepare(MappingMode mode, boolean dryRun) {
        if (!dryRun && mode != MappingMode.DETERMINISTIC) {
            client.validateConfiguration();
        }
    }

    @Override
    public MappingReport runMode(
            MappingMode mode,
            boolean dryRun,
            AnalysisRequest request,
            FrameworkAnalyzer framework,
            SourceIndex sourceIndex,
            IrIndex irIndex,
            VariableMatcher deterministicMatcher,
            ProgressListener listener
    ) {
        if (mode == MappingMode.HYBRID) {
            return new HybridResolver(client, config)
                    .resolve(dryRun, request, framework, sourceIndex, irIndex, deterministicMatcher, listener);
        }
        if (mode == MappingMode.LLM) {
            return new FullLlmMapper(client, config)
                    .mapAll(dryRun, request, framework, sourceIndex, irIndex, listener);
        }
        return deterministicMatcher.match(sourceIndex, irIndex, listener, framework::isSyntheticConstantHolder);
    }

    // finds the matching LlmClient plugin from ServiceLoader using LLM_PROVIDER from .env
    private static LlmClient discoverClient(EnvConfig config) {
        String desired = config.get("LLM_PROVIDER", AzureOpenAiClient.PROVIDER_ID).toLowerCase();
        Map<String, LlmClient> discovered = new TreeMap<>();
        for (LlmClient c : ServiceLoader.load(LlmClient.class)) {
            discovered.put(c.providerId().toLowerCase(), c);
        }
        LlmClient match = discovered.get(desired);
        if (match != null) {
            return match;
        }
        if (AzureOpenAiClient.PROVIDER_ID.equals(desired)) {
            return new AzureOpenAiClient(config);
        }
        throw new IllegalStateException("Unknown LLM_PROVIDER '" + desired
                + "'. Available LlmClient SPI plugins: " + discovered.keySet());
    }
}
