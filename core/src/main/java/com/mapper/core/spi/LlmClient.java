package com.mapper.core.spi;

import com.mapper.core.model.LlmCapabilities;
import com.mapper.core.model.LlmRequest;
import com.mapper.core.model.LlmResponse;

// plug-and-play SPI for any LLM provider (Azure OpenAI, OpenAI, Gemini, Anthropic, Ollama, vLLM)
public interface LlmClient {

    // unique provider identifier matched against LLM_PROVIDER in .env (e.g. "azure-openai")
    String providerId();

    // active model or deployment name
    String modelId();

    // capability flags for schema and parameter handling
    LlmCapabilities capabilities();

    // validates that required .env credentials are present before starting a run
    void validateConfiguration();

    // executes a structured JSON completion request (with caching and retries handled by the client)
    LlmResponse completeJson(LlmRequest request);
}
