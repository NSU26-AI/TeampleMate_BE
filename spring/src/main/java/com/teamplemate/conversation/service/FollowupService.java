/*
 * 팔로업 질문 보내기(F-11, 도구 send_message의 FOLLOWUP).
 * 메시지와 followups 기록은 한 트랜잭션이다. 둘 중 하나만 남지 않는다.
 *
 * 누가 부르나: MessageToolController.
 * 무엇을 부르나: task 도메인의 TaskQueryService(할 일과 담당자 확인), MessageService,
 *              FollowupLimitPolicy(하루 1회), 방 시계(RoomClockPort).
 */
package com.teamplemate.conversation.service;

import com.teamplemate.conversation.dto.BlockedTask;
import com.teamplemate.conversation.entity.Followup;
import com.teamplemate.conversation.entity.Message;
import com.teamplemate.conversation.entity.MessageKind;
import com.teamplemate.conversation.entity.ReplyClass;
import com.teamplemate.conversation.entity.SenderKind;
import com.teamplemate.conversation.entity.Visibility;
import com.teamplemate.conversation.repository.FollowupRepository;
import com.teamplemate.conversation.repository.MessageRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.RoomClockPort;
import com.teamplemate.task.service.TaskQueryService;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class FollowupService {

    private final FollowupRepository followups;
    private final MessageRepository messages;
    private final MessageService messageService;
    private final TaskQueryService tasks;
    private final FollowupLimitPolicy limitPolicy;
    private final RoomClockPort clock;

    public FollowupService(FollowupRepository followups, MessageRepository messages, MessageService messageService,
            TaskQueryService tasks, FollowupLimitPolicy limitPolicy, RoomClockPort clock) {
        this.followups = followups;
        this.messages = messages;
        this.messageService = messageService;
        this.tasks = tasks;
        this.limitPolicy = limitPolicy;
        this.clock = clock;
    }

    /**
     * 담당자에게 할 일의 진행 상황을 묻는다. 질문은 팀 대화에 남고 알림은 대상에게만 간다.
     *
     * @param memberId 질문 대상. 이 할 일의 현재 담당자여야 한다
     * @param runId    질문을 보낸 에이전트 실행
     * @return 저장한 질문 메시지
     * @throws ApiException 이 방에 없는 할 일이면 RESOURCE_NOT_FOUND, 비활성·종료했거나 담당자가 아니면
     *                      INVALID_STATE, 오늘 이미 물었으면 FOLLOWUP_LIMIT
     */
    @Transactional
    public Message ask(long roomId, long memberId, long taskId, String text, long runId) {
        // 확인하기 전에 방을 잠근다. 동시에 온 요청은 앞 요청이 커밋한 질문 기록을 보고 거절된다
        messages.lockRoom(roomId);
        requireOpenAssignment(roomId, memberId, taskId);

        Instant now = clock.roomNow(roomId);
        ZoneId zone = clock.roomZone(roomId);
        // 저장된 것은 방 현지 날짜뿐이라, 그 날의 시작 시각으로 바꿔 정책에 넘긴다
        List<Instant> askedAt = followups.findByRoomIdAndMemberId(roomId, memberId).stream()
                .map(followup -> followup.getLocalDate().atStartOfDay(zone).toInstant())
                .toList();
        if (!limitPolicy.canAsk(askedAt, now, zone)) {
            throw new ApiException(ErrorCode.FOLLOWUP_LIMIT);
        }

        Message question = messageService.postTeamNotifying(new NewTeamMessage(roomId, SenderKind.AGENT, null,
                MessageKind.FOLLOWUP, text, null, runId, null), memberId);
        try {
            // saveAndFlush: INSERT를 바로 보내 UNIQUE 위반을 이 자리에서 잡는다
            followups.saveAndFlush(Followup.ask(roomId, memberId, LocalDate.ofInstant(now, zone), taskId,
                    question.getId()));
        } catch (DataIntegrityViolationException e) {
            // 하루 1회의 최종 방어선(uq_followups). 그 밖의 제약 위반은 서버 오류로 남긴다
            if (String.valueOf(e.getMostSpecificCause().getMessage()).contains("uq_followups")) {
                throw new ApiException(ErrorCode.FOLLOWUP_LIMIT);
            }
            throw e;
        }
        return question;
    }

    /**
     * 답이 없는 팔로업 질문의 수. complaint가 "연락에 답이 없다"는 고충의 근거를 확인할 때 쓴다.
     * 누구에게 물었는지는 돌려주지 않는다. 근거는 팀 전체의 건수만 말한다.
     *
     * @param from   세기 시작하는 방 현지 날짜(포함)
     * @param before 세지 않는 첫 날짜. 오늘을 넘기면 아직 답할 시간이 남은 오늘의 질문은 빠진다
     */
    @Transactional(readOnly = true)
    public int countUnanswered(long roomId, LocalDate from, LocalDate before) {
        return followups.countByRoomIdAndReplyMessageIdIsNullAndLocalDateGreaterThanEqualAndLocalDateLessThan(
                roomId, from, before);
    }

    /**
     * 지금 막혀 있는 업무. 회의 안건 초안의 BLOCKED_TASK가 쓴다(호출 주체는 BlockedTask 주석 참고).
     * 조건은 모두 만족해야 한다.
     *  - 그 업무의 가장 최근 응답(respondedAt이 가장 늦은 팔로업)의 분류가 BLOCKED
     *  - 같은 방의 활성 업무이고 DONE·CANCELLED가 아님(task 도메인의 서비스가 정한다)
     *  - 그 답장이 팀 공개(TEAM). 1:1(PRIVATE) 답장 본문은 팀 안건으로 새면 안 되므로 제외한다
     * 예전에 BLOCKED였어도 최근 응답이 달라졌으면 이미 풀린 것이라 뺀다.
     *
     * @return 업무 ID 오름차순. 없으면 빈 목록
     */
    @Transactional(readOnly = true)
    public List<BlockedTask> currentBlockedTasks(long roomId) {
        // 활성이고 끝나지 않은 업무만 대상이다. 제목도 여기서 얻는다(다른 도메인 저장소는 직접 읽지 않는다)
        Map<Long, String> titles = tasks.openTaskTitles(roomId);

        // 사람 구분 없이 업무별 최신 1건만 본다: 재배분으로 담당이 바뀐 뒤 이전 담당자의 BLOCKED가 덮이는 것이 의도다
        // 최근 응답 순으로 읽으므로 업무마다 처음 만나는 팔로업이 가장 최근 응답이다
        Map<Long, Followup> latestByTask = new LinkedHashMap<>();
        for (Followup followup : followups
                .findByRoomIdAndReplyMessageIdIsNotNullAndRespondedAtIsNotNullOrderByRespondedAtDescIdDesc(roomId)) {
            if (titles.containsKey(followup.getTaskId())) {
                latestByTask.putIfAbsent(followup.getTaskId(), followup);
            }
        }

        // 최근 응답이 BLOCKED인 것만 남기고, 그 답장 메시지를 한 번에 읽는다
        List<Followup> blocked = latestByTask.values().stream()
                .filter(followup -> followup.getReplyClass() == ReplyClass.BLOCKED)
                .toList();
        Map<Long, Message> replies = new LinkedHashMap<>();
        messages.findAllById(blocked.stream().map(Followup::getReplyMessageId).toList())
                .forEach(message -> replies.put(message.getId(), message));

        return blocked.stream()
                .filter(followup -> {
                    Message reply = replies.get(followup.getReplyMessageId());
                    // 방과 공개 범위를 다시 확인한다: 다른 방·비공개 답장은 절대 내보내지 않는다
                    return reply != null && reply.getRoomId() == roomId && reply.getVisibility() == Visibility.TEAM;
                })
                .map(followup -> new BlockedTask(followup.getTaskId(), titles.get(followup.getTaskId()),
                        replies.get(followup.getReplyMessageId()).getBody()))
                .sorted(Comparator.comparingLong(BlockedTask::taskId))
                .toList();
    }

    // 다른 방의 할 일은 404(get), 이 방에 있어도 지금 그 사람이 하고 있는 일이 아니면 409
    private void requireOpenAssignment(long roomId, long memberId, long taskId) {
        tasks.get(roomId, taskId);
        boolean assigned = tasks.openTasks(roomId).stream()
                .anyMatch(task -> task.taskId() == taskId && Objects.equals(task.assigneeMemberId(), memberId));
        if (!assigned) {
            throw new ApiException(ErrorCode.INVALID_STATE, "진행 중인 할 일의 담당자에게만 질문할 수 있습니다.");
        }
    }
}
