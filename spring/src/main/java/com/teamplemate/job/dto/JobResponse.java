package com.teamplemate.job.dto;

public record JobResponse(String id, String kind, String status, String stage, String resourceType,
        String resourceId, String errorCode, boolean manualEntryAvailable) { }
