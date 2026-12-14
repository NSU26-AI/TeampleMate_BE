# 방 멤버 권한 연동

`CurrentMemberPort`는 Spring Security가 인증한 JWT 사용자와 해당 방의 활성 멤버를 연결한다. B 외부 API는 기존 포트 호출을 유지하며 실제 어댑터가 `RoomMemberService`를 호출한다. 임시 `UnavailableCurrentMemberAdapter`는 제거했다.

## 반환값과 오류

| 요청자 상태 | 결과 |
|---|---|
| 활성 사용자 + 해당 방 ACTIVE OWNER | 해당 방 memberId, owner=true |
| 활성 사용자 + 해당 방 ACTIVE MEMBER | 해당 방 memberId, owner=false |
| 미인증·잘못된 토큰·없는 사용자·탈퇴 사용자 | 401 UNAUTHENTICATED |
| 활성 사용자지만 비멤버·LEFT 멤버·다른 방 멤버·없는 방 | 403 FORBIDDEN |

사용자 ID는 JWT의 `sub`에서 읽고, 방 멤버 ID는 DB의 `room_members.id`를 반환한다. 임의 사용자 헤더나 JWT의 방장 관련 claim을 권한 근거로 쓰지 않는다. 방장 여부는 DB 멤버 역할로 정한다. JWT 서명·만료·issuer·용도는 기존 Security 필터가 검증한다.

사용자 활성 상태와 방 멤버 상태는 매 요청 조회한다. 이미 발급한 JWT가 남아 있어도 탈퇴·퇴장 뒤에는 B API를 호출할 수 없다. UserService의 활성 상태 확인에서 발생한 AuthException은 어댑터가 B의 ApiException으로 변환해 500 대신 공통 형식의 401을 반환한다. 오류는 `{code, message, requestId, fieldErrors}`이며 본문의 requestId와 X-Request-Id가 일치한다.

CurrentMemberPort는 외부 HTTP 요청의 SecurityContext를 사용한다. 인증 컨텍스트가 없는 백그라운드 작업은 401로 거절하며 사용자나 방장을 임의로 만들어 주지 않는다.

## B API에서 확인할 흐름

1. 카카오 로그인 후 access JWT를 발급받고 A021로 방을 생성한다.
2. 같은 JWT로 `GET /api/v1/rooms/{roomId}/tasks`를 호출하면 업무 목록을 조회할 수 있다.
3. 담당자를 미리 지정하지 않는 업무 생성은 OWNER와 MEMBER 모두 가능하다. 생성 이력의 actor는 사용자 ID가 아닌 해당 방 memberId다.
4. 방장은 다른 멤버가 만든 업무를 수정할 수 있다. 현재 담당자가 아닌 일반 멤버는 수정 시 403이다. 이 판단은 기존 B 서비스가 수행하며 포트는 신뢰할 수 있는 memberId와 owner 여부를 전달한다.

허용된 프론트 Origin에서 기존 B 수정 API를 호출하도록 CORS에 PATCH·PUT을 추가했다. 허용 Origin과 인증 정책은 그대로 적용한다.

초대·입장 API는 이 작업에 포함하지 않는다. 통합 테스트의 일반 멤버는 테스트 DB fixture로 추가한다. RoomClockPort·표시 이름·후보 가용 시간·마일스톤·투표·푸시 등 다른 포트와 B API의 멱등 처리 적용 범위는 이번 작업에서 바꾸지 않는다.

## 검증

Java 21과 Docker가 필요하다. 테스트는 개발 DB 대신 임시 PostgreSQL을 사용한다.

```bash
cd spring
./gradlew test --tests com.teamplemate.room.port.CurrentMemberAdapterTest \
  --tests com.teamplemate.room.RoomAccessApiTest
./scripts/test-auth-integration.sh
```

어댑터 단위 테스트는 인증 객체·JWT sub 검증과 오류 변환을 확인한다. 통합 테스트는 실제 JWT·실제 포트·PostgreSQL로 OWNER·MEMBER·비멤버·퇴장·탈퇴·다른 방·헤더 위조·B 업무 권한과 CORS를 검증한다. 기존 카카오 Fake 로그인→refresh→방 생성 통합 테스트에도 B 업무 목록 조회를 연결했다. 기존 B 테스트의 Fake는 유지한다.

이번 단계에는 새 DB 마이그레이션이 없다. 선행 방 생성 PR #37의 rooms·room_members 테이블이 필요하다.
