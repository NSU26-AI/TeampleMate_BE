/*
 * 규칙 초안의 독립 검토(A107, F-20). 도구 review_proposal의 뒤에 있다.
 * 흐름: 권한·버전 확인(트랜잭션) -> 검토 에이전트 호출(트랜잭션 밖) -> 결과 검증 -> 저장(새 트랜잭션).
 *
 * 누가 부르나: RuleProposalController. 도구 한도와 호출 기록은 그 앞의 ToolCallAspect가 처리한다.
 * 무엇을 부르나: ProposalReviewRecorder, MemberNamePort, ReviewGatewayPort.
 *
 * 이 클래스에는 @Transactional을 두지 않는다. AI 호출이 최대 90초라 그동안 DB 연결과 행 잠금을 붙잡지 않기 위해서다.
 */
package com.teamplemate.complaint.service;

import com.teamplemate.complaint.dto.ProposalKeyRequest;
import com.teamplemate.complaint.dto.ReviewResultResponse;
import com.teamplemate.complaint.port.MemberNamePort;
import com.teamplemate.complaint.port.ReviewGatewayPort;
import com.teamplemate.complaint.port.ReviewGatewayPort.Verdict;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.util.Set;
import org.springframework.stereotype.Service;

@Service
public class ProposalReviewService {

    // openapi ReviewResult.failureReasons의 값. 그 밖의 값이 오면 판정 전체를 믿지 않는다
    private static final Set<String> FAILURE_REASONS =
            Set.of("REPORTER_INFERENCE", "TARGETING", "EVIDENCE_MISMATCH");

    private final ProposalReviewRecorder recorder;
    private final MemberNamePort memberNames;
    private final ReviewGatewayPort gateway;

    public ProposalReviewService(ProposalReviewRecorder recorder, MemberNamePort memberNames,
            ReviewGatewayPort gateway) {
        this.recorder = recorder;
        this.memberNames = memberNames;
        this.gateway = gateway;
    }

    /**
     * 지금 버전의 초안을 검토하고 결과를 저장한다. 이미 검토한 버전이면 저장된 결과를 돌려준다.
     *
     * @param pathProposalId 주소의 제안 ID. 본문의 proposalId와 같아야 한다
     * @throws ApiException INVALID_FIELD_COMBINATION(두 ID가 다름), APPROVAL_VERSION_MISMATCH(버전·해시),
     *                      DEPENDENCY_UNAVAILABLE(이름 목록·검토 에이전트를 쓸 수 없거나 판정이 계약 밖).
     *                      권한 오류는 ProposalReviewRecorder.prepare 참고. 실패하면 아무것도 저장하지 않는다
     */
    public ReviewResultResponse review(long pathProposalId, ProposalKeyRequest request) {
        if (pathProposalId != Long.parseLong(request.proposalId())) {
            throw new ApiException(ErrorCode.INVALID_FIELD_COMBINATION);
        }
        ProposalReviewRecorder.Target target = recorder.prepare(request);
        if (target.stored() != null) {
            return target.stored();
        }
        Verdict verdict = gateway.review(target.roomId(), target.proposalId(), target.version(), target.text(),
                target.options(), memberNames.findAllNames(target.roomId()), target.evidence());
        requireValid(verdict);
        return recorder.save(target, verdict);
    }

    // 통과인데 사유가 있거나 모르는 사유면 판정을 저장하지 않는다(ai/app/schemas/review.py와 같은 규칙)
    private void requireValid(Verdict verdict) {
        boolean contradicted = verdict.passed() && !verdict.failureReasons().isEmpty();
        boolean unknown = verdict.failureReasons().stream()
                .anyMatch(reason -> reason == null || !FAILURE_REASONS.contains(reason));
        if (contradicted || unknown) {
            throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
        }
    }
}
