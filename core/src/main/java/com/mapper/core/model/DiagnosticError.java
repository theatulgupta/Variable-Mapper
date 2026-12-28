package com.mapper.core.model;

// records a non-fatal error from any pipeline stage without aborting the run
public record DiagnosticError(String stage, String target, String message) {
}
