package com.mapper.core.model;

import java.nio.file.Path;
import java.util.List;

// captures project paths and analysis flags for a single mapper run
public record AnalysisRequest(
        Path projectDir,
        Path sourceDir,
        Path classesDir,
        List<Path> extraClasspath,
        String mainClass,
        Path outputRoot,
        String callGraphAlgorithm,
        boolean includeLibraries,
        boolean allAppMethods,
        String configuredProjectName
) {
    public AnalysisRequest {
        extraClasspath = List.copyOf(extraClasspath);
    }

    public AnalysisRequest(
            Path projectDir,
            Path sourceDir,
            Path classesDir,
            List<Path> extraClasspath,
            String mainClass,
            Path outputRoot,
            String callGraphAlgorithm,
            boolean includeLibraries,
            boolean allAppMethods
    ) {
        this(projectDir, sourceDir, classesDir, extraClasspath, mainClass, outputRoot, callGraphAlgorithm, includeLibraries, allAppMethods, null);
    }

    public String projectName() {
        if (configuredProjectName != null && !configuredProjectName.isBlank()) {
            return configuredProjectName.trim();
        }
        Path normalized = projectDir.toAbsolutePath().normalize();
        Path name = normalized.getFileName();
        return name == null ? "project" : name.toString();
    }
}
