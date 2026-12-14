/*
 * 고충 원문을 유형, 요약, 심각 여부로 분류해 달라고 AI에게 묻는 포트.
 *
 * 누가 부르나: ComplaintClassificationService. DB 트랜잭션 밖에서 부른다.
 * 무엇을 부르나: 구현은 HttpComplaintClassifierAdapter(AI 서버 호출).
 */
package com.teamplemate.complaint.port;

import com.teamplemate.complaint.entity.ComplaintCategory;

/** 고충 분류. */
public interface ComplaintClassifierPort {

    /**
     * @param text 고충 원문. 구현은 로그나 예외 메시지에 남기면 안 된다
     * @return 분류 결과. summary는 AI가 쓴 글이라 저장하기 전에 호출자가 검사해야 한다
     * @throws com.teamplemate.shared.error.ApiException 분류를 받지 못하면 DEPENDENCY_UNAVAILABLE
     */
    Classification classify(long roomId, long complaintId, String text);

    /** 분류 결과. */
    record Classification(ComplaintCategory category, String summary, boolean serious) {}
}
