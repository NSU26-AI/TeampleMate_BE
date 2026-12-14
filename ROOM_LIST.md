# 내 방 목록 A020

`GET /api/v1/rooms`는 JWT 사용자 본인이 ACTIVE 멤버로 참여 중인 방만 반환한다. OWNER와 MEMBER를 모두 포함하고 LEFT 멤버십과 다른 사용자의 방은 제외한다. 방 단계가 CLOSED여도 멤버십이 ACTIVE이면 포함한다.

```http
GET /api/v1/rooms?limit=20
Authorization: Bearer <accessToken>
```

응답은 `{items: Room[], nextCursor: string | null}`이며 목록이 없으면 `items=[]`, `nextCursor=null`이다. 목록 조회에는 Idempotency-Key가 필요하지 않다. JWT 사용자 ID를 사용하므로 임의 userId 쿼리나 사용자 헤더로 다른 사용자를 선택할 수 없다. 사용자 활성 상태도 매 요청 확인하며 미인증·없는 사용자·탈퇴는 공통 형식의 401이다.

## 페이지 이동

- limit의 기본값은 20, 범위는 1~100이다. 빈 값·공백·소수·범위 밖 값은 400 VALIDATION_ERROR다.
- 정렬은 방의 created_at 내림차순, 같은 시각이면 id 내림차순이다. 마지막으로 반환한 방의 시각과 ID를 커서에 담는다.
- 다음 요청에서는 서버가 반환한 nextCursor를 cursor에 그대로 보낸다. null이면 마지막 페이지다. cursor를 생략하면 첫 페이지다.
- cursor는 사용자와 형식 버전, 생성 시각, 방 ID를 담은 Base64URL 문자열이다. 잘못된 형식·범위·다른 사용자의 커서는 400이다. 조회 쿼리는 커서와 별도로 현재 사용자의 ACTIVE 멤버십을 항상 검사한다.
- 조회 중 새 방이 생겨도 이미 받은 항목이 다음 페이지에 다시 나오지 않는다. 퇴장한 방은 다음 요청부터 제외한다. 멤버십 변경 전체를 고정하는 스냅샷은 아니다.

```http
GET /api/v1/rooms?limit=20&cursor=<previousNextCursor>
Authorization: Bearer <accessToken>
```

## Room 필드

방 ID는 문자열이다. 이름·마감·timezone·phase·version·complaintBatchTime·isDemo는 실제 저장된 설정을 반환한다. 배치 시각은 방 현지 시각의 HH:mm이며 TIME을 LocalTime으로 직접 읽고 써 UTC 변환을 적용하지 않는다.

진행률은 `완료 단계 수 × 100 / 전체 단계 수`의 소수점 이하를 버린 값이다. 방의 활성 업무 중 CANCELLED가 아닌 업무의 체크리스트를 모두 합산한다. DONE 업무도 포함하고, 미확정 계획 등 is_active=false 업무는 제외한다. 집계할 단계가 없으면 0이다. 업무별 진행률의 평균이나 완료 업무 수의 비율은 사용하지 않는다.

room 서비스는 RoomTaskProgressPort로 task 서비스의 일괄 집계를 호출한다. 다른 도메인의 Repository·Entity를 직접 읽지 않는다. 집계는 현재 페이지에 포함된 방에 한해 한 번 수행한다.

회의·마일스톤 도메인이 아직 없으므로 nextMeetingId와 nextMilestoneId는 null이다. 방 홈·수정·멤버 목록·초대·입장은 이 작업에 포함하지 않는다.

## 실행·검증

```bash
# 저장소 루트: 새 조회 인덱스 적용
./scripts/db-up.sh
cd spring
./gradlew test --tests com.teamplemate.room.RoomListApiTest
./scripts/test-auth-integration.sh
```

테스트는 실제 JWT와 임시 PostgreSQL로 멤버십 필터·빈 목록·동일 시각 정렬·연속 페이지·중간 생성/퇴장·실제 방 설정·체크리스트 진행률·오류 응답을 검증한다. 카카오 Fake 로그인→refresh→방 생성→목록 조회도 인증 통합 테스트에 포함한다.

`V202612142350__a_room_list_indexes.sql`은 목록 조회용 인덱스 2개만 추가한다. 기존 SQL·업무 데이터·과거 배치 시각 값은 수정하지 않는다.
