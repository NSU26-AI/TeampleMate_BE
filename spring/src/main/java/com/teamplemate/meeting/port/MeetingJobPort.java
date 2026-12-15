/*
 * 회의 정리 작업(jobs)의 상태를 기록하는 포트. jobs 테이블과 AsyncJob은 팀원 PR #78 소유라 아직 main에 없다.
 *
 * 누가 부르나: RecordingProcessService(작업 만들기), RecordingPipeline(단계 표시, 성공, 실패).
 * 무엇을 부르나: 인터페이스만 있다. #78이 병합되면 jobs를 쓰는 어댑터가 구현한다.
 *             그 전까지 기본 빈은 UnavailableMeetingJobAdapter(503)이고, 테스트는 FakeMeetingJobPort를 쓴다.
 *
 * stage 값은 ERD jobs.stage와 같다: CONVERT, STT, EXTRACT, ASSIGN.
 *
 * 트랜잭션 계약(구현체가 지켜야 한다):
 *  - create: 호출자의 트랜잭션에 참여한다(REQUIRED). A048의 회의 PROCESSING 전환, 멱등 기록과 한 묶음으로 커밋되어야
 *    "작업만 남고 회의는 그대로"인 상태가 생기지 않는다.
 *  - advance, succeed, fail: 항상 자체 새 트랜잭션에서 커밋한다(REQUIRES_NEW). 비동기 스레드처럼 트랜잭션이 없는 곳,
 *    이미 끝난 트랜잭션의 afterCommit 콜백처럼 "붙을 트랜잭션이 없거나 커밋이 끝난" 곳에서 불러도 기록이 남아야 한다.
 *    REQUIRED로 구현하면 afterCommit에서 불린 fail이 이미 커밋된 트랜잭션에 합류해 DB에 기록되지 않을 수 있다.
 */
package com.teamplemate.meeting.port;

public interface MeetingJobPort {

    /** 단계 값. 문자열 오타를 막으려고 상수로 둔다. */
    String CONVERT = "CONVERT";
    String STT = "STT";
    String EXTRACT = "EXTRACT";
    String ASSIGN = "ASSIGN";

    /**
     * MEETING_PROCESS 종류의 작업을 QUEUED로 만든다.
     *
     * @param ownerUserId 요청한 사용자(users.id). 작업 조회 권한(OWNER)의 기준이다
     * @return 새 작업 ID
     */
    long create(long ownerUserId, long roomId, long meetingId);

    /** 작업을 RUNNING으로 두고 지금 단계를 표시한다. 화면이 2초마다 폴링해 진행을 보여 준다. */
    void advance(long jobId, String stage);

    /** 작업을 SUCCEEDED로 닫는다. */
    void succeed(long jobId);

    /**
     * 작업을 FAILED로 닫는다.
     *
     * @param errorCode 사용자에게 공개 가능한 오류 코드. 프롬프트, 스택, 전사 원문을 넣지 않는다
     */
    void fail(long jobId, String errorCode);
}
