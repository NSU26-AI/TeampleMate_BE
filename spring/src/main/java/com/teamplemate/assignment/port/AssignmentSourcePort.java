package com.teamplemate.assignment.port;

import java.util.List;

public interface AssignmentSourcePort {
    void requireAvailable(long roomId, List<Long> fileIds);
    List<SourceFile> read(long roomId, List<Long> fileIds);

    record SourceFile(String role, String mimeType, byte[] content) {
        @Override public String toString() { return "AssignmentSourceFile[redacted]"; }
    }
}
