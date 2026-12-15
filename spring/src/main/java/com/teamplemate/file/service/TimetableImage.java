package com.teamplemate.file.service;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import org.springframework.web.multipart.MultipartFile;

final class TimetableImage {
    static final int MAX_BYTES = 10 * 1024 * 1024;
    private static final byte[] PNG = {(byte) 137, 80, 78, 71, 13, 10, 26, 10};
    private TimetableImage() { }

    static Validated read(MultipartFile file) {
        String name = file.getOriginalFilename();
        if (name == null || name.isBlank() || name.codePointCount(0, name.length()) > 255
                || name.contains("/") || name.contains("\\") || name.codePoints().anyMatch(Character::isISOControl)) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
        if (file.getSize() > MAX_BYTES) throw new ApiException(ErrorCode.FILE_TOO_LARGE);
        String lower = name.toLowerCase(Locale.ROOT);
        String mime;
        if (lower.endsWith(".png")) mime = "image/png";
        else if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) mime = "image/jpeg";
        else throw new ApiException(ErrorCode.UNSUPPORTED_FILE_TYPE);
        if (file.getContentType() == null || !mime.equalsIgnoreCase(file.getContentType())) {
            throw new ApiException(ErrorCode.UNSUPPORTED_FILE_TYPE);
        }
        byte[] bytes;
        try (var input = file.getInputStream()) { bytes = input.readNBytes(MAX_BYTES + 1); }
        catch (IOException ex) { throw new ApiException(ErrorCode.VALIDATION_ERROR); }
        if (bytes.length == 0) throw new ApiException(ErrorCode.VALIDATION_ERROR);
        if (bytes.length > MAX_BYTES) throw new ApiException(ErrorCode.FILE_TOO_LARGE);
        boolean signature = mime.equals("image/png") ? bytes.length >= 8 && Arrays.equals(PNG, Arrays.copyOf(bytes, 8))
                : bytes.length >= 3 && bytes[0] == (byte) 255 && bytes[1] == (byte) 216 && bytes[2] == (byte) 255;
        if (!signature) throw new ApiException(ErrorCode.UNSUPPORTED_FILE_TYPE);
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw new ApiException(ErrorCode.UNSUPPORTED_FILE_TYPE);
            var reader = readers.next();
            try {
                reader.setInput(input, true, true);
                String format = reader.getFormatName();
                if (!(mime.equals("image/png") ? format.equalsIgnoreCase("png") : format.equalsIgnoreCase("jpeg"))
                        || reader.getWidth(0) < 1 || reader.getHeight(0) < 1) {
                    throw new ApiException(ErrorCode.UNSUPPORTED_FILE_TYPE);
                }
            } finally { reader.dispose(); }
        } catch (IOException | IllegalArgumentException ex) { throw new ApiException(ErrorCode.UNSUPPORTED_FILE_TYPE); }
        try {
            return new Validated(name, mime, bytes, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        } catch (NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
    }

    record Validated(String name, String mimeType, byte[] content, String sha256) {
        @Override public String toString() { return "Validated[redacted]"; }
    }
}
