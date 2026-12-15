package com.teamplemate.assignment.port;

import com.teamplemate.assignment.dto.AssignmentResponse.AssignmentContent;
import java.util.List;

public interface AssignmentExtractionPort {
    AssignmentContent extract(String sourceText, List<AssignmentSourcePort.SourceFile> files);
}
