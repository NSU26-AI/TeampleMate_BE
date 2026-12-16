/*
 * 테스트용 ReportRoomPort. 방별 사실, 활성 팀원, 요청자의 팀원 ID를 미리 넣고 호출한 방 ID를 기록한다.
 * 값을 넣지 않은 방은 없는 방(RESOURCE_NOT_FOUND)으로 본다. signOut 은 인증 없는 요청(UNAUTHENTICATED)을 흉내 낸다.
 */
package com.teamplemate.shared.port;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public final class FakeReportRoomPort implements ReportRoomPort {

    private final Map<Long, RoomFacts> rooms = new HashMap<>();
    private final Map<Long, List<Long>> active = new HashMap<>();
    private final Map<Long, Long> subjects = new HashMap<>();
    private final List<Long> calls = new ArrayList<>();
    private boolean signedOut;
    // 동시성 테스트용: 스레드마다 다른 요청자를 흉내 낸다. 값이 있으면 전역 값보다 먼저 쓴다
    private final ThreadLocal<Map<Long, Long>> perThread = ThreadLocal.withInitial(HashMap::new);

    /** 이 방의 요청자 팀원 ID를 "지금 스레드에서만" 정한다. */
    public void setSubjectOnThisThread(long roomId, long memberId) {
        perThread.get().put(roomId, memberId);
    }

    /** 이 스레드에서 정한 요청자를 지운다(스레드 풀 재사용 대비). */
    public void clearThread() {
        perThread.remove();
    }

    public void setRoom(long roomId, String name, String phase, ZoneId zone) {
        rooms.put(roomId, new RoomFacts(name, phase, zone));
    }

    /** 데모 방 여부까지 정해서 방을 넣는다(데모 방은 마무리 전에도 리포트를 만들 수 있다). */
    public void setRoom(long roomId, String name, String phase, ZoneId zone, boolean demo) {
        rooms.put(roomId, new RoomFacts(name, phase, zone, demo));
    }

    public void setActiveMembers(long roomId, List<Long> memberIds) {
        active.put(roomId, List.copyOf(memberIds));
    }

    /** 이 방에서 요청자의 팀원 ID를 정한다. 탈퇴한 본인도 값이 있을 수 있다. */
    public void setSubject(long roomId, long memberId) {
        subjects.put(roomId, memberId);
    }

    /** 이후 subjectMemberId 를 인증 실패(401)로 만든다. */
    public void signOut() {
        signedOut = true;
    }

    @Override
    public RoomFacts room(long roomId) {
        calls.add(roomId);
        RoomFacts facts = rooms.get(roomId);
        if (facts == null) {
            throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND);
        }
        return facts;
    }

    @Override
    public List<Long> activeMemberIds(long roomId) {
        calls.add(roomId);
        return active.getOrDefault(roomId, List.of());
    }

    @Override
    public Optional<Long> subjectMemberId(long roomId) {
        calls.add(roomId);
        if (signedOut) {
            throw new ApiException(ErrorCode.UNAUTHENTICATED);
        }
        Long local = perThread.get().get(roomId);
        return Optional.ofNullable(local != null ? local : subjects.get(roomId));
    }

    public List<Long> calls() {
        return calls;
    }

    /** 넣은 값과 호출 기록을 모두 지운다. */
    public void clear() {
        rooms.clear();
        active.clear();
        subjects.clear();
        calls.clear();
        signedOut = false;
    }
}
