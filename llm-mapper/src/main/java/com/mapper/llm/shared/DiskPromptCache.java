package com.mapper.llm.shared;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.mapper.core.model.LlmRequest;
import com.mapper.core.model.LlmResponse;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;

// content-addressed SHA-256 disk cache so identical prompts cost $0 and return in <1ms on re-runs
public final class DiskPromptCache {

    private static final String CACHE_VERSION = "v1";

    private final boolean enabled;
    private final Path cacheRoot;
    private final ObjectMapper mapper;

    public DiskPromptCache(boolean enabled, Path cacheRoot) {
        this.enabled = enabled;
        this.cacheRoot = cacheRoot;
        this.mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    }

    public Optional<LlmResponse> get(String providerId, String modelId, String apiVersion, LlmRequest request) {
        if (!enabled) {
            return Optional.empty();
        }
        Path file = cacheFile(providerId, modelId, apiVersion, request);
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            CachedEntry entry = mapper.readValue(file.toFile(), CachedEntry.class);
            if (entry == null || entry.rawJson() == null || entry.rawJson().isBlank()) {
                return Optional.empty();
            }
            return Optional.of(new LlmResponse(
                    entry.rawJson(),
                    entry.promptTokens(),
                    entry.cachedPromptTokens(),
                    entry.completionTokens(),
                    0L,
                    true,
                    entry.modelId()
            ));
        } catch (IOException ignored) {
            return Optional.empty();
        }
    }

    public void put(String providerId, String modelId, String apiVersion, LlmRequest request, LlmResponse response) {
        if (!enabled || response == null || response.rawJson() == null || response.rawJson().isBlank()) {
            return;
        }
        Path file = cacheFile(providerId, modelId, apiVersion, request);
        try {
            Files.createDirectories(file.getParent());
            CachedEntry entry = new CachedEntry(
                    CACHE_VERSION,
                    providerId,
                    modelId,
                    apiVersion,
                    request.schemaName(),
                    response.promptTokens(),
                    response.cachedPromptTokens(),
                    response.completionTokens(),
                    response.rawJson()
            );
            Path tmp = Files.createTempFile(file.getParent(), file.getFileName().toString(), ".tmp");
            try {
                mapper.writeValue(tmp.toFile(), entry);
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException moveEx) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException ignored) {
            // cache write failures are non-fatal
        }
    }

    // builds a deterministic SHA-256 file path from the full request settings and prompt text
    private Path cacheFile(String providerId, String modelId, String apiVersion, LlmRequest request) {
        String keyMaterial = String.join("\n---\n",
                CACHE_VERSION,
                providerId,
                modelId,
                apiVersion == null ? "" : apiVersion,
                request.cacheNamespace() == null ? "" : request.cacheNamespace(),
                request.schemaName(),
                Double.toString(request.temperature()),
                Integer.toString(request.maxCompletionTokens()),
                request.jsonSchema(),
                request.systemPrompt(),
                request.userPrompt()
        );
        String hash = sha256Hex(keyMaterial);
        String safeBucket = sanitize(providerId + "-" + modelId);
        return cacheRoot.resolve(safeBucket).resolve(hash.substring(0, 2)).resolve(hash + ".json");
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 not available", ex);
        }
    }

    // keeps only safe filename characters for the cache bucket directory name
    private static String sanitize(String raw) {
        return raw.replaceAll("[^a-zA-Z0-9._-]", "_");
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CachedEntry(
            String cacheVersion,
            String providerId,
            String modelId,
            String apiVersion,
            String schemaName,
            int promptTokens,
            int cachedPromptTokens,
            int completionTokens,
            String rawJson
    ) {
    }
}
