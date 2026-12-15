/*
 * 전사 전체 기록 조회(A052). 발언을 sequence 오름차순으로 cursor 페이지로 읽는다.
 *
 * 누가 부르나: TranscriptController(방 구성원 확인은 호출자).
 * 무엇을 쓰나: meeting 도메인의 저장소. cursor 규칙은 다른 목록 API(메시지)와 같다: 마지막으로 보낸 항목의 값.
 */
package com.teamplemate.meeting.service;

import com.teamplemate.meeting.dto.UtterancePage;
import com.teamplemate.meeting.dto.UtteranceResponse;
import com.teamplemate.meeting.entity.Utterance;
import com.teamplemate.meeting.repository.MeetingRepository;
import com.teamplemate.meeting.repository.UtteranceRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.util.List;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TranscriptService {

    // openapi limit: 기본 50, 1~200
    private static final int DEFAULT_LIMIT = 50;
    private static final int MAX_LIMIT = 200;

    private final MeetingRepository meetings;
    private final UtteranceRepository utterances;

    public TranscriptService(MeetingRepository meetings, UtteranceRepository utterances) {
        this.meetings = meetings;
        this.utterances = utterances;
    }

    /**
     * @param cursor 이전 응답의 nextCursor(마지막으로 보낸 발언의 sequence). 처음이면 null
     * @param limit  null이면 50
     * @throws ApiException RESOURCE_NOT_FOUND(이 방의 회의가 아님), VALIDATION_ERROR(cursor나 limit이 잘못됨)
     */
    @Transactional(readOnly = true)
    public UtterancePage page(long roomId, long meetingId, String cursor, Integer limit) {
        meetings.findByIdAndRoomId(meetingId, roomId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        int size = limit == null ? DEFAULT_LIMIT : limit;
        if (size < 1 || size > MAX_LIMIT) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR, "limit은 1~200이어야 합니다.");
        }
        // 다음 페이지가 있는지 알려고 1건을 더 읽는다
        List<Utterance> found = utterances.findByMeetingIdAndSequenceGreaterThanOrderBySequence(meetingId,
                after(cursor), Limit.of(size + 1));
        List<Utterance> page = found.subList(0, Math.min(size, found.size()));
        String nextCursor = found.size() > size ? String.valueOf(page.get(size - 1).getSequence()) : null;
        return new UtterancePage(page.stream().map(UtteranceResponse::of).toList(), nextCursor);
    }

    // cursor는 sequence(1 이상의 정수)다. 처음이면 0보다 큰 모든 발언을 읽도록 0을 쓴다
    private static int after(String cursor) {
        if (cursor == null) {
            return 0;
        }
        try {
            int value = Integer.parseInt(cursor);
            if (value >= 0) {
                return value;
            }
        } catch (NumberFormatException e) {
            // 아래에서 같은 오류로 답한다
        }
        throw new ApiException(ErrorCode.VALIDATION_ERROR, "cursor가 올바르지 않습니다.");
    }
}
