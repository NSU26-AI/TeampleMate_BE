# 방 홈 A022

`GET /api/v1/rooms/{roomId}`는 해당 방의 ACTIVE 멤버에게 200 Room 응답을 반환한다. OWNER와 일반 MEMBER 모두 조회할 수 있다. CurrentMemberPort로 사용자 활성 상태와 방 소속을 확인한 후 방 설정과 진행률을 읽는다.

```http
GET /api/v1/rooms/123
Authorization: Bearer <accessToken>
```

roomId는 1 이상 signed BIGINT 범위의 십진수 문자열이다. 0·음수·선행 0·소수·숫자가 아닌 값·범위 초과 값은 400 VALIDATION_ERROR다. 조회에는 Idempotency-Key가 필요하지 않다.

## 응답

내 방 목록 A020의 같은 방과 동일한 Room 필드·계산 규칙을 사용한다. ID는 문자열이고 이름·최종 마감·timezone·phase·version·complaintBatchTime·isDemo는 실제 방 설정을 반환한다. 배치 시각은 방 현지 시각의 HH:mm이다. 방 단계가 CLOSED여도 ACTIVE 멤버는 조회할 수 있다.

진행률은 활성·취소되지 않은 업무의 전체 체크리스트 완료 비율을 정수로 버린 값이다. DONE 업무는 포함하고 is_active=false 업무는 제외하며 단계가 없으면 0이다. 기존 RoomTaskProgressPort로 task 서비스의 집계를 사용한다. 회의·마일스톤 구현 전까지 nextMeetingId와 nextMilestoneId는 null이다.

저장 엔티티를 직접 반환하지 않으며 ownerMemberId·userId·demoClockAt·동의 기록·고충 연결 정보는 응답에 넣지 않는다. 응답에 Cache-Control: no-store와 새 X-Request-Id를 부여한다.

## 접근 제어와 오류

| 요청자 상태 | 응답 |
|---|---|
| 해당 방 ACTIVE OWNER 또는 MEMBER | 200 Room |
| 미인증·잘못된 토큰·없는 사용자·탈퇴 사용자 | 401 UNAUTHENTICATED |
| 비멤버·LEFT·다른 방의 멤버 또는 방장·없는 방 | 403 FORBIDDEN |
| 잘못된 roomId 형식·범위 | 400 VALIDATION_ERROR |

없는 방도 먼저 멤버십을 검사하므로 기존 CurrentMemberPort의 403 계약을 유지한다. 사용자 헤더나 query의 userId로 다른 사용자 권한을 선택할 수 없다. 같은 JWT라도 퇴장 후 재요청하면 거절한다. 오류 본문은 `{code, message, requestId, fieldErrors}`이며 requestId는 X-Request-Id와 일치한다.

## 검증

Java 21과 Docker가 필요하다. 테스트는 개발 DB 대신 임시 PostgreSQL을 사용한다.

```bash
cd spring
./gradlew test --tests com.teamplemate.room.RoomHomeApiTest
./scripts/test-auth-integration.sh
```

실제 JWT로 OWNER·MEMBER·비멤버·LEFT·탈퇴·잘못된 ID·방 설정·진행률 갱신·내 방 목록과 응답 일치를 검증한다. 기존 카카오 Fake 로그인→refresh→방 생성→목록 조회 흐름에도 방 홈 조회를 연결했다.

이 단계는 새 DB 마이그레이션을 추가하지 않는다. 선행 PR #40의 권한 연동과 #43의 목록·집계 기반을 재사용한다. 두 PR이 열려 있는 동안 방 홈 PR의 main 대비 diff에도 선행 변경이 보이며, 먼저 병합하면 방 홈 변경만 남는다. 방 수정·멤버 목록·초대·입장 API는 이번 작업 범위에 포함하지 않는다.
