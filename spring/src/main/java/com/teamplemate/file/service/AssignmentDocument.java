package com.teamplemate.file.service;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import org.springframework.web.multipart.MultipartFile;

final class AssignmentDocument {
    static final int MAX_BYTES = 20 * 1024 * 1024;
    private AssignmentDocument() { }

    static Validated read(MultipartFile file) {
        String name = file.getOriginalFilename();
        if (name == null || name.isBlank() || name.codePointCount(0, name.length()) > 255
                || name.contains("/") || name.contains("\\") || name.codePoints().anyMatch(Character::isISOControl)) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
        if (file.getSize() > MAX_BYTES) throw new ApiException(ErrorCode.FILE_TOO_LARGE);
        String lower = name.toLowerCase(Locale.ROOT);
        String mime = lower.endsWith(".pdf") ? "application/pdf"
                : lower.endsWith(".png") ? "image/png"
                : lower.endsWith(".jpg") || lower.endsWith(".jpeg") ? "image/jpeg" : null;
        if (mime == null || file.getContentType() == null || !mime.equalsIgnoreCase(file.getContentType())) {
            throw new ApiException(ErrorCode.UNSUPPORTED_FILE_TYPE);
        }
        byte[] bytes;
        try (var input = file.getInputStream()) { bytes = input.readNBytes(MAX_BYTES + 1); }
        catch (IOException ex) { throw new ApiException(ErrorCode.VALIDATION_ERROR); }
        if (bytes.length == 0) throw new ApiException(ErrorCode.VALIDATION_ERROR);
        if (bytes.length > MAX_BYTES) throw new ApiException(ErrorCode.FILE_TOO_LARGE);
        boolean valid = switch (mime) {
            case "application/pdf" -> pdf(bytes);
            case "image/png" -> bytes.length >= 8 && (bytes[0] & 0xff) == 137 && bytes[1] == 80
                    && bytes[2] == 78 && bytes[3] == 71 && bytes[4] == 13 && bytes[5] == 10
                    && bytes[6] == 26 && bytes[7] == 10;
            default -> bytes.length >= 3 && (bytes[0] & 0xff) == 0xff && (bytes[1] & 0xff) == 0xd8
                    && (bytes[2] & 0xff) == 0xff;
        };
        if (!valid) throw new ApiException(ErrorCode.UNSUPPORTED_FILE_TYPE);
        try {
            String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            return new Validated(name, mime, bytes, digest);
        } catch (NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
    }

    private static boolean pdf(byte[] bytes) {
        if (bytes.length < 10 || bytes[0] != '%' || bytes[1] != 'P' || bytes[2] != 'D' || bytes[3] != 'F' || bytes[4] != '-') return false;
        int start = Math.max(0, bytes.length - 1024);
        for (int i = start; i + 4 < bytes.length; i++) if (bytes[i] == '%' && bytes[i + 1] == '%' && bytes[i + 2] == 'E' && bytes[i + 3] == 'O' && bytes[i + 4] == 'F') return true;
        return false;
    }

    record Validated(String name, String mimeType, byte[] content, String sha256) {
        @Override public String toString() { return "AssignmentDocument[redacted]"; }
    }
}
