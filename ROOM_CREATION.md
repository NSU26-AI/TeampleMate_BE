# 방 생성 A021

`POST /api/v1/rooms`는 로그인한 활성 사용자의 방과 OWNER 멤버를 함께 만든다. [내 방 목록](ROOM_LIST.md)과 [방 홈](ROOM_HOME.md)으로 생성한 방을 조회할 수 있다. B 외부 API의 CurrentMemberPort는 [방 멤버 권한 안내](ROOM_ACCESS.md)에 따라 연결했다. 수정·초대 API와 다른 B 포트 연동은 후속 작업이다.

## 요청

카카오 로그인 후 받은 access JWT와 `Idempotency-Key`를 보낸다. 멱등 처리 기반은 선행 PR #35에 의존한다.

```http
POST /api/v1/rooms
Authorization: Bearer <accessToken>
Content-Type: application/json
Idempotency-Key: 463019d6-2111-4537-8fa5-1653fb08eb0e

{
  "name": "팀플 프로젝트",
  "deadlineAt": "2027-01-01T21:00:00+09:00",
  "nickname": "방장별명",
  "shareSchedule": true,
  "acceptContributionNotice": true
}
```

- `timezone`을 생략하면 `Asia/Seoul`이다. 명시할 때는 유효한 ZoneId 문자열을 보낸다. null·공백·잘못된 값은 거절한다.
- 방 이름은 1~100자, 방 닉네임은 2~10자다. Unicode code point로 세고 공백만 있는 값과 제어 문자는 거절한다. 전역 프로필 닉네임은 바꾸지 않는다.
- `deadlineAt`은 offset이 포함된 ISO 8601 문자열이며 새 방의 마감은 현재 시각보다 뒤여야 한다. DB에는 UTC 시각을 저장한다. 저장 응답 재전송에는 새 생성의 마감 검사를 다시 적용하지 않는다.
- 동의 필드 2개는 JSON boolean `true`가 필수다. 누락·null·false·문자열 `"true"`는 400이다. 본문에 없는 필드는 거절한다. `ownerMemberId`, `phase`, `isDemo` 등을 클라이언트가 지정할 수 없다.
- 시간표 확정 조건은 A029 초대 입장의 규칙이므로 A021에는 적용하지 않는다.

## 성공 응답

성공은 201이며 최초 생성과 동일 요청 재전송 모두 같은 상태·JSON 값을 반환한다. ID는 문자열이다.

```json
{
  "id": "123",
  "name": "팀플 프로젝트",
  "deadlineAt": "2027-01-01T12:00:00Z",
  "timezone": "Asia/Seoul",
  "phase": "PLANNING",
  "version": 1,
  "progressPercent": 0,
  "nextMeetingId": null,
  "nextMilestoneId": null,
  "complaintBatchTime": "21:00",
  "isDemo": false
}
```

공유 동의와 기여 안내 확인 시각은 서버가 생성자 멤버에 기록한다. 방·멤버·동의 기록·멱등 응답은 한 DB 트랜잭션으로 저장하고 실패 시 함께 롤백한다. 순환 FK를 초기화하는 동안만 방장 연결을 비워 두며, 커밋 시 같은 방의 활성 OWNER가 반드시 존재하도록 복합 FK와 지연 제약 트리거로 검사한다. 기존 B 테이블에는 FK를 추가하지 않는다.

## 재요청과 오류 확인

1. 같은 JWT·멱등 키·본문으로 두 번 요청한다. 응답 `id`는 같고 방과 멤버는 한 번만 생성된다. `X-Request-Id`는 HTTP 요청마다 새로 발급한다.
2. 같은 키로 `name`만 다른 유효한 요청을 보낸다. 409 `IDEMPOTENCY_KEY_REUSED`다.
3. 동시에 같은 키로 처리 중인 요청이 있으면 409 `REQUEST_IN_PROGRESS`다. 처리 종료 후 같은 키·본문으로 재시도하면 저장 응답을 반환한다.
4. 키 누락·공백·100자 초과나 잘못된 입력은 400 `VALIDATION_ERROR`다. JSON 외 Content-Type은 415 `VALIDATION_ERROR`다.
5. 미인증·탈퇴 사용자·없는 사용자는 401 `UNAUTHENTICATED`다. 저장 응답 재전송도 활성 사용자 검사를 거친다.

오류 본문은 `{code, message, requestId, fieldErrors}`다. 예상하지 못한 저장 실패는 500 `INTERNAL_ERROR`이며 DB 오류 원문을 반환하지 않는다. 오류 응답은 멱등 저장 대상이 아니므로 같은 키로 재시도할 수 있다.

## 자동 검증

Java 21과 실행 중인 Docker가 필요하다. Testcontainers의 임시 PostgreSQL을 사용하며 개발 DB를 비우지 않는다.

```bash
cd spring
./gradlew test --tests 'com.teamplemate.room.*'
# 기존 Spring 전체 테스트와 인증 통합 테스트
./scripts/test-auth-integration.sh
```

`RoomCreationApiTest`는 실제 JWT 인증, 입력 타입·동의, 응답 계약, 최초 version, 멱등 재전송·본문 충돌·동시 요청, 멤버 저장·커밋 실패 롤백을 검증한다. `RoomSchemaTest`는 방장 없는 방, 다른 방의 방장, 교체 없이 방장을 비활성화하는 변경을 DB가 거절하는지 확인한다.

로컬 DB에는 `./scripts/db-up.sh`로 새 마이그레이션 `V202612142330__a_create_rooms.sql`을 적용한다. 기존 SQL이나 개발 DB 데이터는 수정하지 않는다.
