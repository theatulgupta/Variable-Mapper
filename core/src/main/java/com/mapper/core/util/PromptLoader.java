package com.mapper.core.util;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

// loads plain-text prompt templates from classpath resources relative to a plugin or module class
public final class PromptLoader {

    private PromptLoader() {
    }

    public static String load(Class<?> owner, String resourcePath) {
        try (InputStream in = owner.getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new IllegalStateException("Prompt resource not found: " + resourcePath
                        + " (relative to " + owner.getName() + ")");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to read prompt resource: " + resourcePath, ex);
        }
    }
}
