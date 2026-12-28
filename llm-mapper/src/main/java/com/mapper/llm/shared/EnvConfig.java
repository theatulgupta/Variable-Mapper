package com.mapper.llm.shared;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

// reads LLM settings from .env (current or parent repo root) with OS environment variable precedence
public final class EnvConfig {

    private final Map<String, String> values;

    public EnvConfig(Map<String, String> values) {
        this.values = Map.copyOf(values);
    }

    public static EnvConfig load() {
        Map<String, String> merged = new LinkedHashMap<>();
        Path envFile = resolveEnvFile();
        if (envFile != null) {
            try {
                List<String> lines = Files.readAllLines(envFile, StandardCharsets.UTF_8);
                for (String rawLine : lines) {
                    String line = rawLine.trim();
                    if (line.isEmpty() || line.startsWith("#")) {
                        continue;
                    }
                    if (line.startsWith("export ")) {
                        line = line.substring("export ".length()).trim();
                    }
                    int eq = line.indexOf('=');
                    if (eq > 0) {
                        String key = line.substring(0, eq).trim();
                        String val = stripQuotes(line.substring(eq + 1).trim());
                        merged.put(key, val);
                    }
                }
            } catch (IOException ignored) {
                // fall back to OS environment variables if .env cannot be read
            }
        }
        // OS environment variables always override .env file entries
        System.getenv().forEach((k, v) -> {
            if (v != null && !v.isBlank()) {
                merged.put(k, v.trim());
            }
        });
        return new EnvConfig(merged);
    }

    public String get(String key, String defaultValue) {
        String val = values.get(key);
        return (val == null || val.isBlank()) ? defaultValue : val.trim();
    }

    public String require(String key) {
        String val = values.get(key);
        if (val == null || val.isBlank()) {
            throw new IllegalStateException("Missing required configuration key '" + key
                    + "' in .env or environment variables. See .env.example for required settings.");
        }
        return val.trim();
    }

    public int getInt(String key, int defaultValue) {
        String val = values.get(key);
        if (val == null || val.isBlank()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(val.trim());
        } catch (NumberFormatException ex) {
            return defaultValue;
        }
    }

    public double getDouble(String key, double defaultValue) {
        String val = values.get(key);
        if (val == null || val.isBlank()) {
            return defaultValue;
        }
        try {
            return Double.parseDouble(val.trim());
        } catch (NumberFormatException ex) {
            return defaultValue;
        }
    }

    public boolean getBoolean(String key, boolean defaultValue) {
        String val = values.get(key);
        if (val == null || val.isBlank()) {
            return defaultValue;
        }
        return Boolean.parseBoolean(val.trim());
    }

    private static Path resolveEnvFile() {
        Path direct = Path.of(".env");
        if (Files.isRegularFile(direct)) {
            return direct;
        }
        Path parent = Path.of("..").resolve(".env").normalize();
        return Files.isRegularFile(parent) ? parent : null;
    }

    private static String stripQuotes(String s) {
        if (s.length() >= 2 && ((s.startsWith("\"") && s.endsWith("\"")) || (s.startsWith("'") && s.endsWith("'")))) {
            return s.substring(1, s.length() - 1);
        }
        return s;
    }
}
