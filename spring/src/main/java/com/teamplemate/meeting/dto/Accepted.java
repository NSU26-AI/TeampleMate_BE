/* openapi Accepted. 비동기 작업을 받았다는 202 응답이다. pollAfterMs는 계약상 2000 하나뿐이다. */
package com.teamplemate.meeting.dto;

public record Accepted(String jobId, String status, int pollAfterMs) {

    private static final int POLL_AFTER_MS = 2000;

    /** 방금 만든 작업(QUEUED). */
    public static Accepted queued(long jobId) {
        return new Accepted(Long.toString(jobId), "QUEUED", POLL_AFTER_MS);
    }
}
