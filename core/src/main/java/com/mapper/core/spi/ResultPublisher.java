package com.mapper.core.spi;

import com.mapper.core.model.IrIndex;
import com.mapper.core.model.AnalysisRequest;
import com.mapper.core.model.FrameworkDescriptor;
import com.mapper.core.model.MappingReport;

// plugin hook for writing final mappings and diagnostic files to disk
public interface ResultPublisher {
    void publish(
            AnalysisRequest request,
            FrameworkDescriptor descriptor,
            IrIndex analysisOutput,
            MappingReport mappingReport
    );
}
