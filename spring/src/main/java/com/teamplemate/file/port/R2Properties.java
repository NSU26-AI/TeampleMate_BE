package com.teamplemate.file.port;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("storage.r2")
public record R2Properties(String accountId, String accessKeyId, String secretAccessKey, String bucket) {
    void requireConfigured() {
        if (accountId == null || !accountId.matches("[0-9a-fA-F]{32}")
                || accessKeyId == null || accessKeyId.isBlank() || secretAccessKey == null || secretAccessKey.isBlank()
                || bucket == null || bucket.isBlank()) throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
    }
    @Override public String toString() { return "R2Properties[redacted]"; }
}
