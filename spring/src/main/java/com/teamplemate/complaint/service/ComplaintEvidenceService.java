/*
 * 고충의 유형에 맞는 기록을 세어 근거가 있는지 확인한다(F-13). 모든 수는 Spring이 계산한다(CLAUDE.md 7절).
 * 근거에는 고충 원문, 팀원 ID, 이름을 넣지 않고 팀 전체의 건수나 배수만 담는다. 누구 이야기인지 드러나지 않게 한다.
 *
 * 누가 부르나: RuleProposalService(A106), ProposalReviewRecorder(A107).
 * 무엇을 부르나: AttendancePort(A 도메인), task의 TaskQueryService, conversation의 FollowupService와
 *              MemberWorkloadService, ComplaintEvidencePolicy, 방 시계(RoomClockPort).
 */
package com.teamplemate.complaint.service;

import com.teamplemate.complaint.entity.ComplaintCategory;
import com.teamplemate.complaint.port.AttendancePort;
import com.teamplemate.conversation.service.FollowupService;
import com.teamplemate.conversation.service.MemberWorkloadService;
import com.teamplemate.shared.port.RoomClockPort;
import com.teamplemate.task.service.TaskQueryService;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

@Service
public class ComplaintEvidenceService {

    // 지각과 답 없는 질문을 세는 기간
    private static final int WINDOW_DAYS = 14;

    private final AttendancePort attendance;
    private final TaskQueryService tasks;
    private final FollowupService followups;
    private final MemberWorkloadService workloads;
    private final ComplaintEvidencePolicy policy;
    private final RoomClockPort clock;
    private final JsonMapper json;

    public ComplaintEvidenceService(AttendancePort attendance, TaskQueryService tasks, FollowupService followups,
            MemberWorkloadService workloads, ComplaintEvidencePolicy policy, RoomClockPort clock, JsonMapper json) {
        this.attendance = attendance;
        this.tasks = tasks;
        this.followups = followups;
        this.workloads = workloads;
        this.policy = policy;
        this.clock = clock;
        this.json = json;
    }

    /**
     * 확인한 근거.
     *
     * @param json      저장할 기록(유형, 근거 문장, 센 값)
     * @param sentences 사람이 읽는 근거 문장. 검토에 넘긴다
     */
    public record Evidence(String json, List<String> sentences) {
    }

    /**
     * @return 기준을 넘는 기록이 있으면 근거, 없거나 확인할 수 없는 유형이면 빈 값
     * @throws com.teamplemate.shared.error.ApiException 기록을 읽지 못하면 DEPENDENCY_UNAVAILABLE
     */
    @Transactional(readOnly = true)
    public Optional<Evidence> verify(long roomId, ComplaintCategory category) {
        return switch (category) {
            case ATTENDANCE -> counted(category, attendance.countLate(roomId,
                    clock.roomNow(roomId).minus(Duration.ofDays(WINDOW_DAYS))), "최근 2주 회의 지각 %d회");
            case DELAY -> counted(category, tasks.countOverdue(roomId, clock.roomNow(roomId)),
                    "마감이 지난 할 일 %d건");
            case NO_RESPONSE -> counted(category, unanswered(roomId), "최근 2주 답이 없는 질문 %d건");
            case WORKLOAD -> workload(roomId);
            case UNVERIFIABLE -> Optional.empty();
        };
    }

    /** verify가 만든 JSON에서 근거 문장만 꺼낸다. 검토 에이전트에게 넘길 때 쓴다. */
    public List<String> sentences(String evidenceJson) {
        List<String> sentences = new ArrayList<>();
        json.readTree(evidenceJson).path("sentences").forEach(node -> sentences.add(node.asString()));
        return sentences;
    }

    // 방 날짜로 14일 전부터 어제까지. 오늘 물은 것은 아직 답할 시간이 있어 뺀다
    private int unanswered(long roomId) {
        Instant now = clock.roomNow(roomId);
        LocalDate today = LocalDate.ofInstant(now, clock.roomZone(roomId));
        return followups.countUnanswered(roomId, today.minusDays(WINDOW_DAYS), today);
    }

    private Optional<Evidence> counted(ComplaintCategory category, int count, String format) {
        if (!policy.enoughCount(count)) {
            return Optional.empty();
        }
        return Optional.of(evidence(category, format.formatted(count), Map.of("count", count)));
    }

    // 업무량은 get_member_workload(A093)와 같은 계산을 쓴다. 업무가 없는 팀원도 0으로 평균에 들어간다
    private Optional<Evidence> workload(long roomId) {
        List<Integer> minutes = workloads.list(roomId).stream().map(member -> member.assignedMinutes()).toList();
        if (!policy.enoughImbalance(minutes)) {
            return Optional.empty();
        }
        long total = minutes.stream().mapToLong(Integer::longValue).sum();
        long max = minutes.stream().mapToLong(Integer::longValue).max().orElse(0);
        // 최댓값 / 평균 = 최댓값 * 인원 / 합. 부풀려 말하지 않게 소수 첫째 자리에서 버린다
        BigDecimal ratio = BigDecimal.valueOf(max * minutes.size())
                .divide(BigDecimal.valueOf(total), 1, RoundingMode.DOWN);
        return Optional.of(evidence(ComplaintCategory.WORKLOAD,
                "업무량이 가장 많은 팀원이 팀 평균의 " + ratio.toPlainString() + "배", Map.of("ratio", ratio)));
    }

    private Evidence evidence(ComplaintCategory category, String sentence, Map<String, ?> observed) {
        // LinkedHashMap: 같은 내용이면 항상 같은 문자열이 되게 키 순서를 고정한다(제안의 contentHash 입력)
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("category", category.name());
        body.put("sentences", List.of(sentence));
        body.put("observed", observed);
        return new Evidence(json.writeValueAsString(body), List.of(sentence));
    }
}
