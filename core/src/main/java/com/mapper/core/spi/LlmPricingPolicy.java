package com.mapper.core.spi;

// loosely coupled pricing hook for computing per-call LLM cost on the go without hardcoding rates in core
public interface LlmPricingPolicy {

    LlmPricingPolicy FREE = (promptTokens, cachedPromptTokens, completionTokens) -> 0.0;

    double estimateCallCostUsd(int promptTokens, int cachedPromptTokens, int completionTokens);
}
