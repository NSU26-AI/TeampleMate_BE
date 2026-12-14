# 팀원 목록 A024

`GET /api/v1/rooms/{roomId}/members`는 활성 방 멤버에게 현재 팀원을 반환한다. OWNER와 일반 MEMBER 모두 조회할 수 있다. 반환 대상은 room_members.status=ACTIVE이면서 users.status=ACTIVE인 사용자다. LEFT 멤버와 탈퇴 사용자는 제외하며 이들의 저장 기록은 삭제하거나 변경하지 않는다.

```http
GET /api/v1/rooms/123/members
Authorization: Bearer <accessToken>
```

응답은 OpenAPI Operation24Response에 맞는 Member 배열이다. items나 data로 감싸지 않으며 페이지네이션과 Idempotency-Key는 필요하지 않다.

```json
[
  {"id":"12","nickname":"팀원별명","role":"MEMBER","status":"ACTIVE","skills":[]},
  {"id":"10","nickname":"방장별명","role":"OWNER","status":"ACTIVE","skills":["FIGMA","SPRING"]}
]
```

## 반환 규칙

- id는 사용자 ID가 아닌 방 멤버 ID를 문자열로 반환한다.
- nickname은 방에서 쓰는 별명이다. 전역 프로필 닉네임 변경으로 바뀌지 않는다.
- role과 status는 해당 방의 저장된 멤버 값이다. 현재 조회 범위에서는 status가 ACTIVE다.
- skills는 사용자 서비스에서 읽는 현재 역량 코드 배열이며 코드 오름차순이다. 역량이 없어도 멤버는 포함하고 skills=[]를 반환한다.
- 멤버 정렬은 공통 규칙인 created_at·id 내림차순이다. 방장을 별도로 앞에 놓지 않는다.
- userId·roomId·카카오 식별자·알림 설정·가입/동의 시각·고충 연결 정보는 응답에 넣지 않는다.

room 서비스는 자신의 멤버 Repository와 사용자 서비스를 호출한다. 사용자 Repository를 직접 읽거나 멤버마다 프로필을 조회하지 않는다. 사용자 서비스는 요청된 ID들의 활성 상태와 역량을 한 번에 조회하며 역량 없는 활성 사용자도 포함한다.

같은 JWT라도 퇴장·탈퇴 뒤에는 다음 요청부터 거절한다. 목록에 표시할 멤버의 퇴장·탈퇴나 역량 변경도 다음 조회에 반영한다. 사용자 헤더나 userId 쿼리로 조회자를 바꿀 수 없다. 응답은 Cache-Control: no-store다.

## 오류

| 상황 | 응답 |
|---|---|
| 미인증·잘못된 토큰·없는 사용자·탈퇴 조회자 | 401 UNAUTHENTICATED |
| 비멤버·LEFT 조회자·다른 방의 멤버 또는 방장·없는 방 | 403 FORBIDDEN |
| 잘못된 roomId 형식·범위 | 400 VALIDATION_ERROR |

roomId는 1 이상 signed BIGINT 범위의 십진수 문자열이다. 0·음수·선행 0·소수·범위 초과는 거절한다. 오류는 `{code, message, requestId, fieldErrors}`이며 requestId와 X-Request-Id가 일치한다.

## 검증

Java 21과 Docker가 필요하며 테스트는 개발 DB 대신 임시 PostgreSQL을 사용한다.

```bash
cd spring
./gradlew test --tests com.teamplemate.room.RoomMemberListApiTest
./scripts/test-auth-integration.sh
```

실제 JWT로 접근 권한·ACTIVE/탈퇴 필터·방 격리·별명·멤버 ID·역량·정렬·응답 필드·잘못된 ID를 검증한다. 카카오 Fake 로그인→refresh→방 생성→팀원 목록 조회도 인증 통합 테스트로 확인한다.

새 DB 마이그레이션과 멤버 추가·퇴장·역할 변경·닉네임 수정 API는 이 단계에 포함하지 않는다. 테스트의 일반 멤버와 역량은 DB fixture로 준비한다.
