package com.mapper.llm.shared;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mapper.core.model.LlmCapabilities;
import com.mapper.core.model.LlmRequest;
import com.mapper.core.model.LlmResponse;
import com.mapper.core.spi.LlmClient;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

// Azure OpenAI implementation of LlmClient using built-in Java 17 HttpClient and strict JSON schemas
public final class AzureOpenAiClient implements LlmClient {

    public static final String PROVIDER_ID = "azure-openai";

    private final EnvConfig config;
    private final ObjectMapper mapper;
    private final HttpClient httpClient;
    private final DiskPromptCache cache;
    private final AtomicLong rateLimitCooldownUntilMillis = new AtomicLong(0L);

    public AzureOpenAiClient() {
        this(EnvConfig.load());
    }

    public AzureOpenAiClient(EnvConfig config) {
        this.config = config;
        this.mapper = new ObjectMapper();
        int timeoutSec = config.getInt("LLM_TIMEOUT_SECONDS", 90);
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(Math.max(10, timeoutSec)))
                .build();
        boolean cacheEnabled = config.getBoolean("LLM_CACHE_ENABLED", true);
        Path cacheDir = Path.of(config.get("LLM_CACHE_DIR", "cache/llm"));
        this.cache = new DiskPromptCache(cacheEnabled, cacheDir);
    }

    @Override
    public String providerId() {
        return PROVIDER_ID;
    }

    @Override
    public String modelId() {
        return config.get("AZURE_OPENAI_DEPLOYMENT", "unset");
    }

    @Override
    public LlmCapabilities capabilities() {
        boolean reasoning = isReasoningModel();
        return new LlmCapabilities(true, !reasoning, reasoning, 128_000);
    }

    @Override
    public void validateConfiguration() {
        config.require("AZURE_OPENAI_ENDPOINT");
        config.require("AZURE_OPENAI_DEPLOYMENT");
        config.require("AZURE_OPENAI_API_KEY");
    }

    // sends a schema-constrained prompt to Azure OpenAI with disk caching and rate-limit retries
    @Override
    public LlmResponse completeJson(LlmRequest request) {
        String deployment = modelId();
        String apiVersion = config.get("AZURE_OPENAI_API_VERSION", "2024-10-21");
        String cacheVersionKey = isReasoningModel()
                ? apiVersion + ":effort=" + config.get("LLM_REASONING_EFFORT", "default")
                : apiVersion;

        Optional<LlmResponse> cached = cache.get(PROVIDER_ID, deployment, cacheVersionKey, request);
        if (cached.isPresent()) {
            return cached.get();
        }

        validateConfiguration();
        String endpoint = config.require("AZURE_OPENAI_ENDPOINT").replaceAll("/+$", "");
        String apiKey = config.require("AZURE_OPENAI_API_KEY");
        URI uri = URI.create(endpoint + "/openai/deployments/" + deployment
                + "/chat/completions?api-version=" + apiVersion);

        String requestBody = buildRequestBody(request);
        int maxRetries = Math.max(1, config.getInt("LLM_MAX_RETRIES", 6));
        int timeoutSec = Math.max(15, config.getInt("LLM_TIMEOUT_SECONDS", 90));

        IOException lastError = null;

        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            try {
                awaitCooldownGateIfActive();
                long startNanos = System.nanoTime();
                HttpRequest httpReq = HttpRequest.newBuilder(uri)
                        .timeout(Duration.ofSeconds(timeoutSec))
                        .header("Content-Type", "application/json")
                        .header("api-key", apiKey)
                        .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                        .build();

                HttpResponse<String> httpResp = httpClient.send(httpReq, HttpResponse.BodyHandlers.ofString());
                int status = httpResp.statusCode();
                if (status >= 200 && status < 300) {
                    long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
                    LlmResponse parsed = parseCompletionResponse(httpResp.body(), elapsedMs, deployment);
                    cache.put(PROVIDER_ID, deployment, cacheVersionKey, request, parsed);
                    return parsed;
                }
                if (status == 429 || status >= 500) {
                    lastError = new IOException("Azure OpenAI HTTP " + status + ": " + truncateError(httpResp.body()));
                    if (attempt < maxRetries) {
                        long waitMs = computeRetryWaitMillis(httpResp, attempt, status == 429);
                        if (status == 429) {
                            long targetUntil = System.currentTimeMillis() + waitMs;
                            rateLimitCooldownUntilMillis.accumulateAndGet(targetUntil, Math::max);
                        }
                        System.err.printf("[llm] HTTP %d (%s) - waiting %.1fs before retry %d/%d%n",
                                status, status == 429 ? "rate limit" : "server error",
                                waitMs / 1000.0, attempt + 1, maxRetries);
                        sleepMillis(waitMs);
                    }
                    continue;
                }
                throw new IllegalStateException("Azure OpenAI non-retryable HTTP " + status + ": " + truncateError(httpResp.body()));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted during Azure OpenAI call", ie);
            } catch (IOException ioEx) {
                lastError = ioEx;
                if (attempt < maxRetries) {
                    try {
                        sleepMillis(computeBackoffMillis(attempt, false));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("Interrupted during Azure OpenAI retry backoff", ie);
                    }
                }
            }
        }
        throw new IllegalStateException("Azure OpenAI request failed after " + maxRetries + " attempts: "
                + (lastError == null ? "unknown error" : lastError.getMessage()), lastError);
    }

    // pauses callers briefly when another request recently hit a 429 rate-limit cooldown
    private void awaitCooldownGateIfActive() throws InterruptedException {
        long until = rateLimitCooldownUntilMillis.get();
        long now = System.currentTimeMillis();
        if (until > now) {
            long stagger = ThreadLocalRandom.current().nextLong(150L, 900L);
            sleepMillis((until - now) + stagger);
        }
    }

    // builds the chat completions JSON body for either reasoning or standard chat models
    private String buildRequestBody(LlmRequest request) {
        try {
            ObjectNode root = mapper.createObjectNode();
            ArrayNode messages = root.putArray("messages");
            boolean reasoning = isReasoningModel();

            ObjectNode sysMsg = messages.addObject();
            sysMsg.put("role", reasoning ? "developer" : "system");
            sysMsg.put("content", request.systemPrompt());

            ObjectNode usrMsg = messages.addObject();
            usrMsg.put("role", "user");
            usrMsg.put("content", request.userPrompt());

            if (reasoning) {
                root.put("max_completion_tokens", request.maxCompletionTokens());
                String effort = config.get("LLM_REASONING_EFFORT", "");
                if (!effort.isBlank()) {
                    root.put("reasoning_effort", effort.toLowerCase(Locale.ROOT));
                }
            } else {
                root.put("temperature", request.temperature());
                root.put("max_tokens", request.maxCompletionTokens());
            }

            ObjectNode respFormat = root.putObject("response_format");
            respFormat.put("type", "json_schema");
            ObjectNode jsonSchema = respFormat.putObject("json_schema");
            jsonSchema.put("name", request.schemaName());
            jsonSchema.put("strict", true);
            JsonNode schemaNode = mapper.readTree(request.jsonSchema());
            jsonSchema.set("schema", schemaNode);

            return mapper.writeValueAsString(root);
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to serialize Azure OpenAI request payload", ex);
        }
    }

    // extracts JSON text and token counts while catching truncated or empty replies
    private LlmResponse parseCompletionResponse(String body, long elapsedMillis, String deployment) throws IOException {
        JsonNode root = mapper.readTree(body);
        JsonNode choices = root.path("choices");
        if (!choices.isArray() || choices.isEmpty()) {
            throw new IOException("Azure OpenAI response contained no choices: " + truncateError(body));
        }
        JsonNode firstChoice = choices.get(0);
        String finishReason = firstChoice.path("finish_reason").asText("");
        if ("length".equalsIgnoreCase(finishReason)) {
            throw new IllegalStateException("Azure OpenAI output was truncated (finish_reason=length). "
                    + "Increase LLM_MAX_COMPLETION_TOKENS or lower LLM_VARS_PER_BATCH in .env.");
        }
        JsonNode message = firstChoice.path("message");
        String content = message.path("content").asText("");
        if (content.isBlank()) {
            String refusal = message.path("refusal").asText("");
            throw new IOException("Azure OpenAI returned empty content" + (refusal.isEmpty() ? "" : " (refusal: " + refusal + ")"));
        }
        int promptTokens = root.path("usage").path("prompt_tokens").asInt(0);
        int cachedPromptTokens = root.path("usage").path("prompt_tokens_details").path("cached_tokens").asInt(0);
        int completionTokens = root.path("usage").path("completion_tokens").asInt(0);
        String actualModel = root.path("model").asText(deployment);
        return new LlmResponse(content, promptTokens, cachedPromptTokens, completionTokens, elapsedMillis, false, actualModel);
    }

    // checks env flag and model name prefix to switch between reasoning and chat parameters
    private boolean isReasoningModel() {
        if (config.getBoolean("LLM_IS_REASONING_MODEL", false)) {
            return true;
        }
        String dep = modelId().toLowerCase(Locale.ROOT);
        for (String prefix : List.of("o1", "o3", "o4", "gpt-5", "gpt-6")) {
            if (dep.startsWith(prefix) || dep.contains("-" + prefix)) {
                return true;
            }
        }
        return false;
    }

    // picks retry delay from Azure rate-limit headers or falls back to capped exponential backoff
    private static long computeRetryWaitMillis(HttpResponse<String> resp, int attempt, boolean isRateLimit) {
        long jitter = ThreadLocalRandom.current().nextLong(350L, 1_400L);
        Optional<String> retryMs = resp.headers().firstValue("x-ms-retry-after-ms");
        if (retryMs.isPresent()) {
            try {
                return Math.min(90_000L, Long.parseLong(retryMs.get().trim()) + jitter);
            } catch (NumberFormatException ignored) {
            }
        }
        Optional<String> retrySec = resp.headers().firstValue("retry-after");
        if (retrySec.isPresent()) {
            try {
                return Math.min(90_000L, (Long.parseLong(retrySec.get().trim()) * 1000L) + jitter);
            } catch (NumberFormatException ignored) {
            }
        }
        return computeBackoffMillis(attempt, isRateLimit);
    }

    private static long computeBackoffMillis(int attempt, boolean isRateLimit) {
        long base = isRateLimit ? 2_000L : 800L;
        long cap = isRateLimit ? 60_000L : 15_000L;
        long exp = base * (1L << Math.min(attempt - 1, 5));
        long jitter = ThreadLocalRandom.current().nextLong(250L, 1_000L);
        return Math.min(cap, exp + jitter);
    }

    private static void sleepMillis(long millis) throws InterruptedException {
        Thread.sleep(Math.max(100L, millis));
    }

    private static String truncateError(String s) {
        if (s == null) {
            return "";
        }
        return s.length() <= 320 ? s : s.substring(0, 320) + "...";
    }
}
