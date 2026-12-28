package com.mapper.llm.shared;

import com.mapper.core.spi.LlmPricingPolicy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

// computes per-call USD cost from .env overrides or the external llm-pricing.properties catalog
public final class LlmCostEstimator implements LlmPricingPolicy {

    private static final String DEFAULT_PRICING_FILE = "llm-pricing.properties";

    private final double inputPer1M;
    private final double cachedPer1M;
    private final double outputPer1M;

    public LlmCostEstimator(double inputPer1M, double cachedPer1M, double outputPer1M) {
        this.inputPer1M = Math.max(0.0, inputPer1M);
        this.cachedPer1M = Math.max(0.0, cachedPer1M);
        this.outputPer1M = Math.max(0.0, outputPer1M);
    }

    public static LlmCostEstimator fromEnv(EnvConfig config) {
        return fromEnv(config, "");
    }

    // resolves rates: .env overrides first, then llm-pricing.properties for the active model, else 0
    public static LlmCostEstimator fromEnv(EnvConfig config, String modelId) {
        Properties catalog = loadCatalog(config.get("LLM_PRICING_FILE", DEFAULT_PRICING_FILE));
        String modelKey = modelId == null ? "" : modelId.trim();

        double input = resolveRate(config, "LLM_INPUT_COST_PER_1M", catalog, modelKey + ".input", 0.0);
        double cached = resolveRate(config, "LLM_CACHED_INPUT_COST_PER_1M", catalog, modelKey + ".cached", input);
        double output = resolveRate(config, "LLM_OUTPUT_COST_PER_1M", catalog, modelKey + ".output", 0.0);
        return new LlmCostEstimator(input, cached, output);
    }

    @Override
    public double estimateCallCostUsd(int promptTokens, int cachedPromptTokens, int completionTokens) {
        int clampedCached = Math.min(Math.max(0, cachedPromptTokens), Math.max(0, promptTokens));
        int uncachedInput = Math.max(0, promptTokens - clampedCached);
        return (uncachedInput * inputPer1M
                + clampedCached * cachedPer1M
                + Math.max(0, completionTokens) * outputPer1M) / 1_000_000.0;
    }

    // rounds accumulated USD totals to 6 decimals for clean JSON and terminal reporting
    public static double roundUsd(double usd) {
        return Math.round(usd * 1_000_000.0) / 1_000_000.0;
    }

    private static double resolveRate(
            EnvConfig config,
            String envKey,
            Properties catalog,
            String catalogKey,
            double fallback
    ) {
        String envRaw = config.get(envKey, "");
        if (!envRaw.isBlank()) {
            try {
                return Math.max(0.0, Double.parseDouble(envRaw));
            } catch (NumberFormatException ignored) {
            }
        }
        String catRaw = catalog.getProperty(catalogKey);
        if (catRaw != null && !catRaw.isBlank()) {
            try {
                return Math.max(0.0, Double.parseDouble(catRaw.trim()));
            } catch (NumberFormatException ignored) {
            }
        }
        return fallback;
    }

    private static Properties loadCatalog(String configuredPath) {
        Properties props = new Properties();
        Path file = resolveCatalogFile(configuredPath);
        if (file == null) {
            return props;
        }
        try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            props.load(reader);
        } catch (IOException ignored) {
            // missing or unreadable pricing catalog safely falls back to .env or 0
        }
        return props;
    }

    private static Path resolveCatalogFile(String configuredPath) {
        Path direct = Path.of(configuredPath);
        if (Files.isRegularFile(direct)) {
            return direct;
        }
        Path parent = Path.of("..").resolve(configuredPath).normalize();
        return Files.isRegularFile(parent) ? parent : null;
    }
}
