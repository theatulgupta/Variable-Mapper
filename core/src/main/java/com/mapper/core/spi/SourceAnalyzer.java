package com.mapper.core.spi;

import com.mapper.core.model.AnalysisRequest;
import com.mapper.core.model.SourceIndex;

// plugin hook for parsing Java source files into our shared SourceIndex model
public interface SourceAnalyzer {
    SourceIndex analyze(AnalysisRequest request);
}
