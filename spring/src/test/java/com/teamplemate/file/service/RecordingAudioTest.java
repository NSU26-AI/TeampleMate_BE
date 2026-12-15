package com.teamplemate.file.service;

import static org.assertj.core.api.Assertions.*;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

/** 녹음 검증의 크기 경계. 상수 200MB를 그대로 올리지 않고 상한을 줄여 경계만 확인한다. */
class RecordingAudioTest {
    private static MockMultipartFile mp3(byte[] bytes) { return new MockMultipartFile("file", "a.mp3", "audio/mpeg", bytes); }

    @Test
    void limitIsTwoHundredMegabytes() {
        assertThat(RecordingAudio.MAX_RECORDING_BYTES).isEqualTo(200L * 1024 * 1024);
    }

    @Test
    void exactlyAtLimitPassesAndOneOverIsRejected() {
        byte[] atLimit = new byte[16]; atLimit[0] = 'I'; atLimit[1] = 'D'; atLimit[2] = '3';
        assertThat(RecordingAudio.read(mp3(atLimit), 16).content()).hasSize(16);
        byte[] over = new byte[17]; over[0] = 'I'; over[1] = 'D'; over[2] = '3';
        assertThatThrownBy(() -> RecordingAudio.read(mp3(over), 16)).isInstanceOfSatisfying(ApiException.class,
                ex -> assertThat(ex.code()).isEqualTo(ErrorCode.FILE_TOO_LARGE));
    }

    @Test
    void emptyFileRejected() {
        assertThatThrownBy(() -> RecordingAudio.read(mp3(new byte[0]))).isInstanceOfSatisfying(ApiException.class,
                ex -> assertThat(ex.code()).isEqualTo(ErrorCode.VALIDATION_ERROR));
    }
}
