package com.teamplemate.file.service;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;
import org.springframework.web.multipart.MultipartFile;

/**
 * 회의 녹음(RECORDING) 업로드 검증. 시간표용 {@link TimetableImage}의 오디오 버전이다.
 *
 * 확장자(m4a/mp3/wav), Content-Type, 파일 앞부분 서명(매직바이트) 세 가지가 서로 맞아야 통과한다.
 * 확장자만 바꾼 임의 파일이 R2 비공개 버킷과 음성 인식 파이프라인으로 들어가는 것을 막기 위해서다.
 */
final class RecordingAudio {
    /**
     * 녹음 한 파일의 크기 상한(200MB).
     * 1시간 안팎의 m4a/mp3 회의 녹음은 보통 수십 MB이고, 무손실 wav도 압축 없는 모노 16kHz면 200MB 안에 든다.
     * 그보다 큰 파일은 서버 메모리(현재 업로드가 byte[]로 읽는다)와 AI 서버 처리 시간이 감당하지 못해 거절한다.
     */
    static final long MAX_RECORDING_BYTES = 200L * 1024 * 1024;

    private static final Set<String> M4A_MIMES = Set.of("audio/mp4", "audio/x-m4a");
    private static final Set<String> MP3_MIMES = Set.of("audio/mpeg");
    private static final Set<String> WAV_MIMES = Set.of("audio/wav", "audio/x-wav");

    private RecordingAudio() { }

    static Validated read(MultipartFile file) { return read(file, MAX_RECORDING_BYTES); }

    /** 상한을 바꿔 경계를 시험할 수 있게 열어 둔 진입점. 운영 코드는 {@link #read(MultipartFile)}만 쓴다. */
    static Validated read(MultipartFile file, long maxBytes) {
        String name = file.getOriginalFilename();
        if (name == null || name.isBlank() || name.codePointCount(0, name.length()) > 255
                || name.contains("/") || name.contains("\\") || name.codePoints().anyMatch(Character::isISOControl)) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
        // 본문을 읽기 전에 선언된 크기로 먼저 거른다
        if (file.getSize() > maxBytes) throw new ApiException(ErrorCode.FILE_TOO_LARGE);
        String lower = name.toLowerCase(Locale.ROOT);
        Format format;
        if (lower.endsWith(".m4a")) format = Format.M4A;
        else if (lower.endsWith(".mp3")) format = Format.MP3;
        else if (lower.endsWith(".wav")) format = Format.WAV;
        else throw new ApiException(ErrorCode.UNSUPPORTED_FILE_TYPE);
        String contentType = file.getContentType() == null ? "" : file.getContentType().toLowerCase(Locale.ROOT);
        if (!format.mimes.contains(contentType)) throw new ApiException(ErrorCode.UNSUPPORTED_FILE_TYPE);
        byte[] bytes;
        try (var input = file.getInputStream()) { bytes = input.readNBytes((int) Math.min(maxBytes + 1, Integer.MAX_VALUE - 8)); }
        catch (IOException ex) { throw new ApiException(ErrorCode.VALIDATION_ERROR); }
        if (bytes.length == 0) throw new ApiException(ErrorCode.VALIDATION_ERROR);
        if (bytes.length > maxBytes) throw new ApiException(ErrorCode.FILE_TOO_LARGE);
        if (!format.matches(bytes)) throw new ApiException(ErrorCode.UNSUPPORTED_FILE_TYPE);
        try {
            return new Validated(name, contentType, bytes, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        } catch (NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
    }

    private enum Format {
        M4A(M4A_MIMES), MP3(MP3_MIMES), WAV(WAV_MIMES);
        private final Set<String> mimes;
        Format(Set<String> mimes) { this.mimes = mimes; }

        /** 파일 앞부분 서명이 확장자가 말하는 형식과 같은지 본다. */
        boolean matches(byte[] b) {
            return switch (this) {
                // MP4 컨테이너: 앞 4바이트는 박스 크기, 4..8바이트가 "ftyp"
                case M4A -> b.length >= 8 && b[4] == 'f' && b[5] == 't' && b[6] == 'y' && b[7] == 'p';
                // ID3 태그로 시작하거나, 태그 없이 MPEG 프레임 동기(0xFF 0xFB/0xF3/0xF2)로 시작
                case MP3 -> (b.length >= 3 && b[0] == 'I' && b[1] == 'D' && b[2] == '3')
                        || (b.length >= 2 && (b[0] & 0xFF) == 0xFF
                            && ((b[1] & 0xFF) == 0xFB || (b[1] & 0xFF) == 0xF3 || (b[1] & 0xFF) == 0xF2));
                // RIFF 컨테이너: 0..4 "RIFF", 8..12 "WAVE"(4..8은 파일 크기)
                case WAV -> b.length >= 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                        && b[8] == 'W' && b[9] == 'A' && b[10] == 'V' && b[11] == 'E';
            };
        }
    }

    record Validated(String name, String mimeType, byte[] content, String sha256) {
        @Override public String toString() { return "Validated[redacted]"; }
    }
}
