/*
 * 팔로업 질문 보내기(F-11, 도구 send_message의 FOLLOWUP).
 * 메시지와 followups 기록은 한 트랜잭션이다. 둘 중 하나만 남지 않는다.
 *
 * 누가 부르나: MessageToolController.
 * 무엇을 부르나: task 도메인의 TaskQueryService(할 일과 담당자 확인), MessageService,
 *              FollowupLimitPolicy(하루 1회), 방 시계(RoomClockPort).
 */
package com.teamplemate.conversation.service;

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
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class FollowupService {

    /** 회의 안건에 넣을 수 있는 팀 공개 막힌 업무 정보. */
    public record BlockedTask(long taskId, String title, String reply) {
    }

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
     * 방 현지 날짜 localDate에 팔로업 질문을 받은 팀원들(데모 "다음 상황으로"가 "오늘 이미 물었는가"를 알 때 쓴다).
     * 고충과 무관한 팔로업 기록만 읽는다.
     */
    @Transactional(readOnly = true)
    public Set<Long> membersAskedOn(long roomId, LocalDate localDate) {
        return followups.findByRoomIdAndLocalDate(roomId, localDate).stream()
                .map(Followup::getMemberId).collect(Collectors.toSet());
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

    /** 최근 분류된 답장이 BLOCKED인 활성 미완료 업무를 조회한다. 개인 메시지 본문은 반환하지 않는다. */
    @Transactional(readOnly = true)
    public List<BlockedTask> currentBlockedTasks(long roomId) {
        Map<Long, String> titles = tasks.openTaskSummaries(roomId).stream()
                .collect(Collectors.toMap(TaskQueryService.OpenTaskSummary::taskId,
                        TaskQueryService.OpenTaskSummary::title));
        List<Followup> blocked = followups.findLatestClassifiedByRoomId(roomId).stream()
                .filter(followup -> followup.getReplyClass() == ReplyClass.BLOCKED)
                .filter(followup -> titles.containsKey(followup.getTaskId()))
                .filter(followup -> followup.getReplyMessageId() != null)
                .toList();
        if (blocked.isEmpty()) {
            return List.of();
        }

        Set<Long> replyIds = blocked.stream().map(Followup::getReplyMessageId).collect(Collectors.toSet());
        Map<Long, String> replies = messages.findAllById(replyIds).stream()
                .filter(message -> message.getRoomId() == roomId && message.getVisibility() == Visibility.TEAM)
                .collect(Collectors.toMap(message -> message.getId(), message -> message.getBody()));
        return blocked.stream()
                .filter(followup -> replies.containsKey(followup.getReplyMessageId()))
                .map(followup -> new BlockedTask(followup.getTaskId(), titles.get(followup.getTaskId()),
                        replies.get(followup.getReplyMessageId())))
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
