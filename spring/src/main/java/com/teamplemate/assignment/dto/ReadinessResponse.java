package com.teamplemate.assignment.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

public record ReadinessResponse(List<Item> items, String summary, Instant checkedAt) {
    public enum Status { READY, INSUFFICIENT, EMPTY }
    public record Item(String rubricItemId, String title, BigDecimal points, Status status,
            int completedTaskCount, int totalTaskCount, List<String> remainingTaskIds) { }
}
