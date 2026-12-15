package com.teamplemate.file.dto;

public record FileResponse(String id, String kind, String name, String mimeType, long sizeBytes, String state) {
    @Override public String toString() { return "FileResponse[id=" + id + ", kind=" + kind + ", state=" + state + "]"; }
}
