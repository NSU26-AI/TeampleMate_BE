package com.teamplemate.assignment.service;

import com.teamplemate.assignment.dto.AssignmentConfirm;
import com.teamplemate.assignment.dto.AssignmentInput;
import com.teamplemate.assignment.dto.AssignmentResponse;
import com.teamplemate.assignment.dto.AssignmentResponse.AssignmentContent;
import com.teamplemate.assignment.dto.AssignmentResponse.Deadline;
import com.teamplemate.assignment.dto.AssignmentResponse.Deliverable;
import com.teamplemate.assignment.dto.AssignmentResponse.Rubric;
import com.teamplemate.assignment.entity.Assignment;
import com.teamplemate.assignment.entity.AssignmentState;
import com.teamplemate.assignment.entity.Milestone;
import com.teamplemate.assignment.entity.RubricItem;
import com.teamplemate.assignment.port.AssignmentSourcePort;
import com.teamplemate.assignment.repository.AssignmentRepository;
import com.teamplemate.assignment.repository.DeliverableRepository;
import com.teamplemate.assignment.repository.MilestoneRepository;
import com.teamplemate.assignment.repository.RubricItemRepository;
import com.teamplemate.job.service.AssignmentJobService;
import com.teamplemate.room.entity.Room;
import com.teamplemate.room.repository.RoomRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.idempotency.IdempotencyService;
import com.teamplemate.shared.idempotency.IdempotentResponse;
import com.teamplemate.shared.port.CurrentMemberPort.CurrentMember;
import com.teamplemate.shared.port.RoomClockPort;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.stream.IntStream;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

@Service
public class AssignmentService {
    private final AssignmentRepository assignments;
    private final DeliverableRepository deliverables;
    private final RubricItemRepository rubricItems;
    private final MilestoneRepository milestones;
    private final RoomRepository rooms;
    private final AssignmentSourcePort sources;
    private final AssignmentJobService jobs;
    private final IdempotencyService idempotency;
    private final RoomClockPort clock;
    private final ApplicationEventPublisher events;
    private final JsonMapper json;

    public AssignmentService(AssignmentRepository assignments, DeliverableRepository deliverables,
            RubricItemRepository rubricItems, MilestoneRepository milestones, RoomRepository rooms,
            AssignmentSourcePort sources, AssignmentJobService jobs, IdempotencyService idempotency,
            RoomClockPort clock, ApplicationEventPublisher events, JsonMapper json) {
        this.assignments = assignments; this.deliverables = deliverables; this.rubricItems = rubricItems;
        this.milestones = milestones; this.rooms = rooms; this.sources = sources; this.jobs = jobs;
        this.idempotency = idempotency; this.clock = clock; this.events = events; this.json = json;
    }

    @Transactional
    public IdempotentResponse<com.teamplemate.timetable.dto.Accepted> importAssignment(long roomId, long userId,
            CurrentMember actor, String key, AssignmentInput input) {
        requireOwner(actor);
        List<Long> fileIds;
        try { fileIds = input.sourceFileIds() == null ? List.of() : input.sourceFileIds().stream().map(Long::parseLong).toList(); }
        catch (NumberFormatException ex) { throw new ApiException(ErrorCode.VALIDATION_ERROR); }
        rooms.lockById(roomId).orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        String scope = idempotency.scope("member:" + actor.memberId(), "POST", "/api/v1/rooms/" + roomId + "/assignment-imports");
        return idempotency.execute(scope, key, input, com.teamplemate.timetable.dto.Accepted.class, () -> {
            sources.requireAvailable(roomId, fileIds);
            Assignment assignment = assignments.lockByRoomId(roomId).orElse(null);
            if (assignment != null && assignment.state() == AssignmentState.CONFIRMED) throw new ApiException(ErrorCode.INVALID_STATE);
            if (assignment != null && jobs.hasPending(roomId, assignment.getId())) throw new ApiException(ErrorCode.REQUEST_IN_PROGRESS);
            if (assignment == null) assignment = assignments.saveAndFlush(Assignment.draft(roomId,
                    fileIds.isEmpty() ? null : fileIds, input.sourceText()));
            else assignment.replaceSources(fileIds.isEmpty() ? null : fileIds, input.sourceText());
            assignments.flush();
            long jobId = jobs.queue(userId, roomId, assignment.getId());
            events.publishEvent(new AssignmentQueued(jobId));
            return new IdempotentResponse<>(202,
                    new com.teamplemate.timetable.dto.Accepted(Long.toString(jobId), "QUEUED", 2000));
        });
    }

    @Transactional(readOnly = true)
    public AssignmentResponse get(long roomId) {
        Assignment assignment = assignments.findByRoomId(roomId).orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        return response(assignment);
    }

    @Transactional
    public AssignmentResponse confirm(long roomId, CurrentMember actor, String key, AssignmentConfirm request) {
        requireOwner(actor);
        rooms.lockById(roomId).orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        String scope = idempotency.scope("member:" + actor.memberId(), "PUT", "/api/v1/rooms/" + roomId + "/assignment/confirmation");
        var result = idempotency.execute(scope, key, request, AssignmentResponse.class,
                () -> new IdempotentResponse<>(200, doConfirm(roomId, request)));
        return result.body();
    }

    private AssignmentResponse doConfirm(long roomId, AssignmentConfirm request) {
        Assignment assignment = assignments.lockByRoomId(roomId).orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        if (assignment.state() != AssignmentState.DRAFT) throw new ApiException(ErrorCode.INVALID_STATE);
        if (assignment.version() != request.version()) throw new ApiException(ErrorCode.VERSION_CONFLICT);
        if (jobs.hasPending(roomId, assignment.getId())) throw new ApiException(ErrorCode.REQUEST_IN_PROGRESS);
        Room room = rooms.lockById(roomId).orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        Instant now = clock.roomNow(roomId);
        Instant deadline = request.deadlineAt().toInstant();
        if (!deadline.isAfter(now)) throw new ApiException(ErrorCode.VALIDATION_ERROR, "최종 마감은 현재보다 뒤여야 합니다.");
        ZoneId zone = ZoneId.of(room.timezone());
        LocalDate today = now.atZone(zone).toLocalDate();
        for (var fixed : request.intermediateDeadlines()) {
            Instant dueAt = fixed.dueAt().toInstant();
            if (!dueAt.isAfter(now) || !dueAt.isBefore(deadline)) {
                throw new ApiException(ErrorCode.VALIDATION_ERROR, "중간 마감은 현재와 최종 마감 사이여야 합니다.");
            }
        }

        deliverables.deleteByAssignmentId(assignment.getId());
        rubricItems.deleteByAssignmentId(assignment.getId());
        milestones.deleteByAssignmentId(assignment.getId());
        deliverables.saveAll(IntStream.range(0, request.deliverables().size()).mapToObj(position -> {
            var item = request.deliverables().get(position);
            return com.teamplemate.assignment.entity.Deliverable.create(assignment.getId(), item.title().strip(), strip(item.description()), position);
        }).toList());
        deliverables.flush();
        var savedDeliverables = deliverables.findByAssignmentIdOrderByPositionAscIdAsc(assignment.getId());
        rubricItems.saveAll(IntStream.range(0, request.rubricItems().size()).mapToObj(position -> {
            var item = request.rubricItems().get(position);
            return RubricItem.create(assignment.getId(), item.title().strip(), item.points(), strip(item.criteria()), position);
        }).toList());
        rubricItems.flush();
        var savedRubrics = rubricItems.findByAssignmentIdOrderByPositionAscIdAsc(assignment.getId());
        milestones.saveAll(IntStream.range(0, request.intermediateDeadlines().size()).mapToObj(position -> {
            var item = request.intermediateDeadlines().get(position);
            return Milestone.fixed(roomId, assignment.getId(), item.title().strip(), today,
                    item.dueAt().toInstant().atZone(zone).toLocalDate(), position);
        }).toList());

        room.updateSettings(null, deadline, null);
        AssignmentContent content = new AssignmentContent(request.title().strip(), request.goal().strip(), deadline,
                request.intermediateDeadlines().stream().map(item -> new Deadline(item.title().strip(), item.dueAt().toInstant())).toList(),
                savedDeliverables.stream().map(item -> new Deliverable(item.getId().toString(), item.title(), item.description())).toList(),
                savedRubrics.stream().map(item -> new Rubric(item.getId().toString(), item.title(), item.points(), item.criteria())).toList());
        assignment.confirm(content.title(), content.goal(), json.writeValueAsString(content), now);
        assignments.flush();
        return response(assignment);
    }

    private AssignmentResponse response(Assignment assignment) {
        AssignmentContent draft = parseContent(assignment.parsedResult());
        AssignmentConfirm confirmed = null;
        if (assignment.confirmedResult() != null) {
            AssignmentContent content = parseContent(assignment.confirmedResult());
            confirmed = new AssignmentConfirm(assignment.version(), content.title(), content.goal(),
                    content.deadlineAt().atOffset(java.time.ZoneOffset.UTC),
                    content.intermediateDeadlines().stream().map(item -> new AssignmentConfirm.FixedDeadline(item.title(), item.dueAt().atOffset(java.time.ZoneOffset.UTC))).toList(),
                    content.deliverables().stream().map(item -> new AssignmentConfirm.DeliverableInput(item.id(), item.title(), item.description())).toList(),
                    content.rubricItems().stream().map(item -> new AssignmentConfirm.RubricInput(item.id(), item.title(), item.points(), item.criteria())).toList());
        }
        return new AssignmentResponse(Long.toString(assignment.getId()), assignment.state(), assignment.version(), draft, confirmed);
    }

    private AssignmentContent parseContent(String raw) {
        if (raw == null) return new AssignmentContent(null, null, null, List.of(), List.of(), List.of());
        return json.readValue(raw, AssignmentContent.class);
    }

    private static String strip(String value) { return value == null ? null : value.strip(); }
    private static void requireOwner(CurrentMember actor) { if (!actor.owner()) throw new ApiException(ErrorCode.FORBIDDEN); }
}
