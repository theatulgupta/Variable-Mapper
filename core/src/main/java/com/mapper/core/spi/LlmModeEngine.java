package com.mapper.core.spi;

import com.mapper.core.matching.VariableMatcher;
import com.mapper.core.model.AnalysisRequest;
import com.mapper.core.model.IrIndex;
import com.mapper.core.model.MappingMode;
import com.mapper.core.model.MappingReport;
import com.mapper.core.model.SourceIndex;
import com.mapper.core.pipeline.ProgressListener;

// SPI implemented by llm-mapper to execute hybrid and full-llm modes without coupling core to HTTP/JSON
public interface LlmModeEngine {

    // validates .env configuration or prints dry-run token estimates
    void prepare(MappingMode mode, boolean dryRun);

    // runs either hybrid (det -> LLM disambiguation -> det cascade) or pure llm mode
    MappingReport runMode(
            MappingMode mode,
            boolean dryRun,
            AnalysisRequest request,
            FrameworkAnalyzer framework,
            SourceIndex sourceIndex,
            IrIndex irIndex,
            VariableMatcher deterministicMatcher,
            ProgressListener listener
    );
}
