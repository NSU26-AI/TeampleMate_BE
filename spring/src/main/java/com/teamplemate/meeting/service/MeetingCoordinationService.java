package com.teamplemate.meeting.service;

import com.teamplemate.meeting.dto.MeetingInput;
import com.teamplemate.meeting.dto.MeetingResponse;
import com.teamplemate.meeting.entity.AgendaSourceKind;
import com.teamplemate.meeting.entity.Meeting;
import com.teamplemate.meeting.entity.MeetingAgendaItem;
import com.teamplemate.meeting.entity.MeetingParticipant;
import com.teamplemate.meeting.port.RoomMemberPort;
import com.teamplemate.room.entity.Room;
import com.teamplemate.room.port.RoomPhasePort;
import com.teamplemate.meeting.repository.MeetingAgendaItemRepository;
import com.teamplemate.meeting.repository.MeetingParticipantRepository;
import com.teamplemate.meeting.repository.MeetingRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.idempotency.IdempotencyService;
import com.teamplemate.shared.idempotency.IdempotentResponse;
import com.teamplemate.shared.port.CurrentMemberPort.CurrentMember;
import java.util.HashSet;
import java.util.List;
import java.util.stream.IntStream;
import org.springframework.stereotype.Service;

@Service
public class MeetingCoordinationService {
    private final MeetingRepository meetings;
    private final MeetingAgendaItemRepository agendas;
    private final MeetingParticipantRepository participants;
    private final RoomMemberPort members;
    private final IdempotencyService idempotency;
    private final RoomPhasePort roomPhases;

    public MeetingCoordinationService(MeetingRepository meetings, MeetingAgendaItemRepository agendas,
            MeetingParticipantRepository participants, RoomMemberPort members, IdempotencyService idempotency,
            RoomPhasePort roomPhases) {
        this.meetings = meetings;
        this.agendas = agendas;
        this.participants = participants;
        this.members = members;
        this.idempotency = idempotency;
        this.roomPhases = roomPhases;
    }

    public IdempotentResponse<MeetingResponse> create(long roomId, CurrentMember actor, String key, MeetingInput input) {
        String route = "/api/v1/rooms/" + roomId + "/meetings";
        return idempotency.execute(idempotency.scope("member:" + actor.memberId(), "POST", route), key, input,
                MeetingResponse.class, () -> persist(roomId, input));
    }

    private IdempotentResponse<MeetingResponse> persist(long roomId, MeetingInput input) {
        List<Long> ids = input.expectedMemberIds().stream().map(Long::valueOf).toList();
        if (new HashSet<>(ids).size() != ids.size()) throw new ApiException(ErrorCode.VALIDATION_ERROR);
        if (ids.stream().anyMatch(id -> !members.isActiveMember(roomId, id))) {
            throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND);
        }
        var meeting = meetings.save(Meeting.draft(roomId));
        roomPhases.advanceTo(roomId, Room.Phase.SCHEDULING);
        long meetingId = meeting.getId();
        participants.saveAll(ids.stream().map(id -> MeetingParticipant.of(meetingId, id)).toList());
        List<String> texts = input.agendaItems() == null ? List.of() : input.agendaItems();
        var items = agendas.saveAll(IntStream.range(0, texts.size())
                .mapToObj(i -> MeetingAgendaItem.of(meetingId, texts.get(i), AgendaSourceKind.MANUAL, null, i))
                .toList());
        return new IdempotentResponse<>(201, MeetingResponse.of(meeting, items));
    }
}
