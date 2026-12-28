package com.mapper.core.spi;

import com.mapper.core.model.IrIndex;
import com.mapper.core.model.AnalysisRequest;
import com.mapper.core.model.FrameworkDescriptor;

// SPI implemented by every framework adapter plugin and discovered via ServiceLoader
public interface FrameworkAnalyzer {
    FrameworkDescriptor descriptor();

    IrIndex analyze(AnalysisRequest request);

    // returns a concise guide explaining this framework's native IR conventions for LLM prompts
    default String irPromptGuide() {
        return "";
    }

    // reports whether an IR variable name is a framework-specific constant holder that must never be mapped
    default boolean isSyntheticConstantHolder(String irVarName) {
        return false;
    }
}
