/*
 * 저장된 스냅샷(report_snapshots.snapshot jsonb)과 팀원별 확인 행(report_confirmations)을 응답 Report로 조립한다.
 *
 * 누가 부르나: ReportService(A081 생성 응답), ReportConfirmService(A082~A084 응답).
 * 무엇을 부르나: MemberDisplayNamePort(닉네임).
 *
 * 생성 응답과 조회 응답이 같은 모양이 되도록 조립 코드를 한 곳에 둔다(중복 복사 금지).
 * 집계 값은 저장된 스냅샷에서만 읽는다. 다시 계산하면 만든 뒤 바뀐 이력이 섞여 contentHash와 어긋나기 때문이다.
 * 응답에는 발언량·점수·순위·고충 내용을 넣지 않는다(PRD F-16). 해당 값이 스냅샷에 없으므로 구조상 들어갈 수 없다.
 */
package com.teamplemate.report.service;

import com.teamplemate.conversation.port.MemberDisplayNamePort;
import com.teamplemate.report.dto.Report;
import com.teamplemate.report.dto.ReportMember;
import com.teamplemate.report.entity.ReportConfirmation;
import com.teamplemate.report.entity.ReportSnapshot;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

@Component
public class ReportAssembler {

    private final MemberDisplayNamePort names;

    public ReportAssembler(MemberDisplayNamePort names) {
        this.names = names;
    }

    /**
     * @param report        조립할 버전
     * @param confirmations 이 버전의 확인 행(없는 팀원은 설명 null, 확인 false로 나온다)
     */
    public Report assemble(ReportSnapshot report, List<ReportConfirmation> confirmations) {
        Map<String, Object> s = report.getSnapshot();
        Map<Long, ReportConfirmation> byMember = confirmations.stream()
                .collect(Collectors.toMap(ReportConfirmation::getMemberId, Function.identity()));

        List<ReportMember> members = new ArrayList<>();
        for (Object raw : (List<?>) s.get("members")) {
            members.add(toMember(report.getRoomId(), (Map<?, ?>) raw, byMember));
        }
        return new Report(Long.toString(report.getId()), report.getVersion(), report.getContentHash(),
                report.getStatus().name(), (String) s.get("courseName"), (String) s.get("teamName"),
                LocalDate.parse((String) s.get("periodStart")), LocalDate.parse((String) s.get("periodEnd")),
                Instant.parse((String) s.get("snapshotAt")).atOffset(ZoneOffset.UTC), members,
                report.getPdfFileId() == null ? null : Long.toString(report.getPdfFileId()));
    }

    private ReportMember toMember(long roomId, Map<?, ?> m, Map<Long, ReportConfirmation> byMember) {
        long memberId = ((Number) m.get("memberId")).longValue();
        // 닉네임 조회는 탈퇴한 팀원도 돌려준다. 방에 기록이 아예 없는 ID일 때만 비어 있으므로 그때 "알 수 없음"을 쓴다(문서에 없는 선택)
        String nickname = names.find(roomId, memberId).orElse("알 수 없음");
        ReportConfirmation c = byMember.get(memberId);
        return new ReportMember(Long.toString(memberId), nickname, strings(m.get("initialTaskIds")),
                strings(m.get("receivedTaskIds")), strings(m.get("completedOnTimeTaskIds")),
                strings(m.get("completedLateTaskIds")), strings(m.get("handedOverTaskIds")),
                ((Number) m.get("attendedMeetings")).intValue(), ((Number) m.get("totalMeetings")).intValue(),
                strings(m.get("evidenceEventIds")), c == null ? null : c.getExplanation(),
                c != null && c.getConfirmedAt() != null);
    }

    // jsonb에서 읽은 숫자 목록(Integer 또는 Long)을 문자열 ID 목록으로 바꾼다
    private static List<String> strings(Object ids) {
        List<String> result = new ArrayList<>();
        for (Object id : (List<?>) ids) {
            result.add(Long.toString(((Number) id).longValue()));
        }
        return result;
    }
}
