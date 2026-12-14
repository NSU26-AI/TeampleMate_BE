# 멱등 처리 연동 (#23)

`shared/idempotency/IdempotencyService`를 사용하는 API에만 적용된다. 기존 B 컨트롤러는 아직 키의 존재만 검사하며, 이 변경으로 자동 적용되지는 않는다. 방 생성(A021)은 별도 기능 작업에서 연결한다.

## 호출 계약

```java
<T> IdempotentResponse<T> execute(
    String scope, String key, Object requestBody,
    Class<T> responseType, Supplier<IdempotentResponse<T>> operation);
```

- `scope(actor, method, route)`로 서버가 확인한 사용자/서비스와 HTTP 메서드, 실제 경로를 묶는다. 실제 경로에는 roomId, taskId 등 경로 변수 값을 포함한다. 결과는 SHA-256 문자열이다.
- actor는 JWT 사용자 ID처럼 검증한 식별자를 쓴다. 본문이나 임의 요청 헤더의 사용자 ID를 믿지 않는다. 내부 API는 검증한 서비스 식별자와 roomId/runId를 포함해 실행 간 재응답을 격리한다. Authorization 토큰 원문은 scope에 넣지 않는다.
- 본문 없는 요청은 `null`을 전달한다. 결과에 영향을 주는 쿼리 파라미터가 있다면 본문과 함께 해시 입력 객체에 포함한다. Map 키 순서는 정렬하고 배열 순서는 유지한다. 입력 DTO의 기본값을 적용한 뒤 전달하면 생략과 명시적 기본값을 같은 요청으로 취급한다.
- key는 공백만 있는 값·제어 문자·100자 초과를 거절한다. UUID를 권장한다. 키를 잘라내거나 자동 생성하지 않는다.
- 반환 타입은 응답 DTO 클래스다. 목록은 Page 같은 DTO로 감싼다. 엔티티나 `ResponseEntity`를 저장하지 않는다. HTTP 상태는 `IdempotentResponse.status()`에, 응답 본문은 `body()`에 있다.

## 외부 B API에 적용하는 예

A057의 기존 컨트롤러에 `IdempotencyService`를 주입하고 다음 구조로 연결한다. 아래는 적용 예이며 현재 컨트롤러가 바뀐 것은 아니다.

```java
// 매 요청마다 인증·방 멤버 권한을 먼저 검사한다. memberId와 userId를 혼동하지 않는다.
long actorMemberId = currentMember.require(roomId).memberId();
String scope = idempotency.scope("room-member:" + actorMemberId, "POST",
        "/api/v1/rooms/" + roomId + "/tasks");
IdempotentResponse<TaskResponse> response = idempotency.execute(
        scope, idempotencyKey, input, TaskResponse.class, () -> {
            long taskId = creation.createManual(roomId, actorMemberId, input.toCommand());
            return new IdempotentResponse<>(201, queries.get(roomId, taskId));
        });
return ResponseEntity.status(response.status()).body(response.body());
```

컨트롤러 반환 타입도 `ResponseEntity<TaskResponse>`로 바꾼다. 고정 `@ResponseStatus`와 중복해서 상태를 정하지 않는다. 생성 결과가 아닌 변경 API는 JPA의 flush 이후 version 등 응답 값이 확정되도록 서비스가 DTO를 만들어야 한다.

재응답에서도 현재 인증·방 소속·자원별 권한 검사를 먼저 수행한다. 탈퇴, 방 퇴장, 권한 변경 뒤에 저장 응답을 읽을 수 있으면 안 된다. A064처럼 대상자 전용인 경우 해당 제안의 소유권도 콜백 밖에서 검사한다. 이미 완료됐는지 등 상태 전이 검사는 콜백 안에서 수행해 성공 응답 재전송을 막지 않는다.

## 내부 도구 연동

현재 `ToolCallAspect`는 메서드 진입 전에 실행 권한을 확인하고 도구 한도를 소비한다. **컨트롤러 본문만 감싸면 재요청도 한도를 소비하므로 부족하다.** 내부 도구에 적용할 때는 다음 순서를 지킨다.

1. 서비스 토큰과 roomId/runId capability, 비공개 실행·자원 접근 권한을 검사한다. 한도 예약은 아직 하지 않는다.
2. 검증된 서비스 + roomId/runId + 실제 도구 경로로 scope를 만든다.
3. `execute`의 콜백 안에서 기존 도구 호출 예약·도구 실행·결과 기록을 수행한다. 저장 응답이 있으면 콜백 전체를 건너뛴다.

기존 AOP에 연결하는 변경과 API별 권한 검증은 각 적용 작업에서 테스트한다. 현재 서비스만 추가한 상태를 내부 도구 멱등 처리 완료로 보지 않는다.

## 응답·트랜잭션

| 상황 | 동작 |
|---|---|
| 동일 scope/key/본문의 완료 요청 | 저장한 성공 HTTP 상태와 JSON 본문 반환, 콜백 실행 안 함 |
| 같은 키에 다른 본문 | 409 `IDEMPOTENCY_KEY_REUSED` |
| 같은 키가 실행 중 | 기다리지 않고 409 `REQUEST_IN_PROGRESS` |
| 잘못된 키 | 400 `VALIDATION_ERROR` |
| 콜백·직렬화·커밋 실패 | 업무 변경과 멱등 기록 롤백, 같은 키로 재시도 가능 |
| 생성부터 24시간 경과 | 해당 키의 만료 기록을 교체하고 새 요청으로 실행 |

B의 `ApiException`과 `ErrorCode`를 사용하므로 B 오류 처리기가 위 코드들을 공통 오류 형식으로 변환한다. 새 A 컨트롤러에서도 `ApiException`을 같은 형식으로 처리해야 한다. 기존 auth/user 전용 처리기에 맡기면 안 된다.

PostgreSQL `pg_try_advisory_xact_lock`으로 scope/key마다 트랜잭션 잠금을 얻는다. 업무 변경과 성공 응답 저장은 같은 트랜잭션에서 커밋된다. 이미 트랜잭션이 있으면 참여하며 최종 커밋까지 잠금을 유지한다. `IN_PROGRESS` 예약은 실행 중에는 미커밋 상태이므로 경쟁 요청은 잠금 획득 실패로 판단한다. 연결이 종료되면 DB가 잠금과 미커밋 변경을 정리한다. 64비트 잠금 해시 충돌은 드물지만 서로 다른 키에 일시적인 `REQUEST_IN_PROGRESS`를 낼 수 있다. 저장 레코드는 전체 scope/key UNIQUE로 구분하므로 다른 요청의 응답을 돌려주지는 않는다.

콜백에서 업무 저장에 `REQUIRES_NEW`를 쓰면 이 원자성이 깨진다. 업무 변경은 같은 DB의 호출자 트랜잭션에 참여해야 한다. HTTP 호출·R2 업로드·실제 푸시 전송은 롤백할 수 없으므로 콜백의 DB 작업과 섞지 않는다. 알림은 커밋 후 리스너 등으로 전달한다. 기존 도구 호출 한도·기록의 별도 트랜잭션은 실패 이력을 남기기 위한 기존 정책이며, 내부 도구 연결 시 별도로 검증해야 한다.

성공 응답만 저장하며 오류 응답·쿠키·Authorization·응답 헤더는 저장하지 않는다. 204는 JSON null을 저장하고 HTTP 본문은 생략한다. 재전송은 JSON 값과 상태를 보존하며 필드 순서·공백까지 보장하지 않는다. 토큰·초대 원문 등 비밀값을 반환하는 API는 저장 정책을 별도로 검토한 뒤 적용한다. requestId는 매 HTTP 요청에서 새로 발급한다.

만료 기록은 해당 키가 다시 사용될 때 제거한다. 전체 만료 기록 정리 스케줄러는 이 작업에 포함하지 않는다. 만료 후에도 중복되면 안 되는 효과는 업무 UNIQUE 제약과 상태 전이로 막아야 한다.

## 마이그레이션·검증

새 파일 `V202612142300__a_create_idempotency_records.sql`을 공통 Flyway 경로에 추가했다. 기존 병합 SQL은 수정하지 않는다. `./scripts/db-up.sh`로 적용한다. 테스트는 개발 DB 대신 Testcontainers의 임시 PostgreSQL을 사용한다.

```bash
cd spring
./gradlew test --tests com.teamplemate.shared.idempotency.IdempotencyServiceTest
```
