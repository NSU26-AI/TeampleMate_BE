# Spring API — 카카오 로그인·방 생성

Java 21과 PostgreSQL이 필요하다. API 계약은 공유 문서의 A001~A006을 따른다.

방 생성 A021도 구현되어 있다. 요청·응답과 재요청 검증은 [방 생성 안내](../ROOM_CREATION.md)를 참고한다. 방 목록·홈 조회와 초대 링크 발급은 아래 안내를 참고한다. 초대 미리보기는 아래 안내를 참고하며 입장은 후속 작업이다.

B 외부 API의 방 멤버 권한은 실제 JWT와 활성 멤버로 확인한다. 반환값·오류·검증 방법은 [방 멤버 권한 안내](../ROOM_ACCESS.md)를 참고한다.

팀원 목록 A024는 ACTIVE 멤버 중 탈퇴 사용자를 제외하고 방 별명·역할·역량을 반환한다. 계약과 검증 방법은 [팀원 목록 안내](../ROOM_MEMBERS.md)를 참고한다.

## 로컬 실행

1. 저장소 루트의 [팀 공통 로컬 DB 안내](../LOCAL_DATABASE.md)에 따라 `./scripts/db-up.sh`를 실행한다. 같은 커밋의 공통 Flyway SQL로 DB와 테이블을 준비한다.
2. `.env.example`을 `.env`로 복사해 값을 채운다. 서명 키 3개는 `openssl rand -hex 32`를 **각각 실행**해 서로 다르게 만든다. 예시 파일에는 실제 키를 넣지 않는다.
3. 카카오 앱에서 카카오 로그인을 활성화하고 REST API 키, Client Secret 설정을 확인한다. Redirect URI를 `KAKAO_REDIRECT_URI`와 정확히 일치하게 등록한다. 닉네임을 받으려면 프로필 닉네임 동의 항목도 설정한다. 닉네임이 없거나 2~10자 조건에 맞지 않으면 기본 닉네임 `카카오사용자`로 가입한다.
4. 환경변수를 주입하고 실행한다. Spring Boot는 `.env`를 자동으로 읽지 않는다. 아래 명령은 직접 작성한 `.env`를 셸에서 읽는다. 공백 등이 들어간 값은 셸 규칙에 맞게 따옴표로 감싼다.

```bash
set -a
source .env
set +a
./gradlew bootRun
```

Flyway가 최초 실행 시 테이블을 만들고 Hibernate는 스키마를 검증한다. `local` 프로필만 HTTP 쿠키를 허용하며 관련 URL은 localhost/127.0.0.1이어야 한다. 운영은 `local` 프로필을 사용하지 않고 모든 인증 URL에 HTTPS를 설정한다. 프론트 Origin에는 경로나 마지막 `/`를 붙이지 않는다.

## 프론트 연동

| 순서 | 요청 | 결과 |
|---|---|---|
| 1 | GET `/api/v1/auth/kakao/authorize` | `{authorizeUrl}`로 브라우저 이동 |
| 2 | 카카오 → GET `/api/v1/auth/kakao/callback?code=...&state=...` | refresh 쿠키 설정, 고정 로그인 완료 URL로 303 |
| 3 | GET `/api/v1/auth/csrf` | `{csrfToken}` |
| 4 | POST `/api/v1/auth/refresh`, `X-CSRF-Token` | `{accessToken, tokenType: "Bearer", expiresIn: 900}` |
| 5 | GET `/api/v1/users/me`, `Authorization: Bearer ...` | `{id, nickname, skills, notificationEnabled}` |
| 6 | POST `/api/v1/auth/logout`, `X-CSRF-Token` | 세션 폐기·refresh 쿠키 만료, 204 |

- authorize·csrf·refresh·logout을 포함해 쿠키가 필요한 요청은 `credentials: 'include'`로 보낸다.
- csrf·refresh·logout은 허용한 프론트 Origin을 검사한다. 브라우저가 동일 Origin GET에서 `Origin`을 생략하면 csrf는 `Sec-Fetch-Site: same-origin` 또는 허용된 `Referer`를 확인한다. refresh·logout은 `Origin`과 `X-CSRF-Token` 모두 필수다. 브라우저는 Origin 헤더를 관리한다.
- refresh는 매번 회전된다. 다음 refresh·logout 전에 csrf를 다시 요청한다. 여러 탭에서 동시에 재발급하면 하나만 성공하므로 프론트에서도 재발급 요청을 직렬화한다.
- 최초 가입 후 프로필 확인 화면 연결은 프론트에서 담당한다. 프로필 수정 API는 이번 범위에 없다.
- URL로 access JWT나 refresh 토큰을 전달하지 않는다. 응답은 `Cache-Control: no-store`다.
- access JWT 수명은 15분, refresh는 마지막 발급부터 14일, state는 5분이다. 로그아웃은 refresh 세션을 폐기하며 발급된 access JWT는 만료까지 유효하다. 탈퇴 상태 사용자는 프로필 조회·재발급·로그인을 거부한다.

## 배포 설정

운영 쿠키는 `__Host-tm_state`, `__Host-tm_refresh`이며 HttpOnly, Secure, Path=/, Domain 생략으로 발급한다. 로컬은 `tm_state`, `tm_refresh`를 사용한다. state 쿠키는 카카오에서 돌아오는 최상위 GET을 위해 항상 SameSite=Lax다.

refresh 쿠키는 기본 SameSite=Lax다. 프론트와 API가 서로 다른 site라면 `AUTH_COOKIE_SAME_SITE=None`과 HTTPS가 필요하다. 브라우저의 타사 쿠키 제한까지 고려하면 같은 site 배포를 권장한다. CORS와 Origin은 `FRONTEND_ORIGIN` 하나만 정확히 허용한다. `FRONTEND_LOGIN_SUCCESS_URI`도 이 Origin 안에 있어야 한다.

인가 코드·토큰·키를 로그에 남기지 않는다. 역방향 프록시에서도 callback의 쿼리 문자열, Authorization·Cookie 헤더, 토큰 응답 본문을 기록하지 않도록 설정한다. 카카오 토큰 교환·사용자 정보 조회는 연결 3초·응답 5초 제한을 두며 외부 오류 원문을 클라이언트에 반환하지 않는다.

## 테스트

기존 도메인의 Testcontainers 통합 테스트와 인증 단위 테스트를 실행한다. Docker가 필요하다.

```bash
./gradlew test
```

Docker가 실행 중이면 다음 스크립트가 임시 pgvector/PostgreSQL 17 컨테이너를 만들고 단위·통합 테스트 후 제거한다. 호스트 포트는 자동 배정하고 localhost에만 노출한다.

```bash
./scripts/test-auth-integration.sh
```

이미 준비한 테스트 DB를 사용할 수도 있다. **통합 테스트는 테이블을 비우므로 `oauth_test`라는 전용 DB만 사용한다.** 테스트는 해당 DB 이름을 컨텍스트 초기화 전에 검사한다.

```bash
TEST_DATABASE_URL=jdbc:postgresql://localhost:55439/oauth_test \
TEST_DATABASE_USERNAME=oauth_test \
TEST_DATABASE_PASSWORD=local-test-only \
./gradlew integrationTest
```

통합 테스트는 Flyway·JPA 검증, 로그인→CSRF→refresh→프로필→logout, 쿠키·CORS·Origin 검증, 동시 가입, 동시 refresh, 실패 시 롤백을 확인한다. 카카오 HTTP 요청은 단위 테스트에서 `MockRestServiceServer`로 검증한다. 테스트 결과는 `build/reports/tests/test/index.html`, `build/reports/tests/integrationTest/index.html`에 생성된다.

실제 카카오 콘솔 설정과 브라우저 로그인은 앱 키·배포 주소를 준비한 뒤 별도로 확인해야 한다.

참고: [카카오 로그인 REST API 공식 문서](https://developers.kakao.com/docs/ko/kakaologin/rest-api)

## 시간표 이미지 업로드

A008 `POST /api/v1/files`의 TIMETABLE 분기를 구현했다. 활성 사용자 JWT와 Idempotency-Key가 필요하며 multipart/form-data의 kind=TIMETABLE과 file 한 개를 보낸다. roomId는 빈 값도 금지하며 추가 필드·중복 필드·중복 파일은 400이다. ASSIGNMENT·RUBRIC·RECORDING은 후속 단계이므로 현재 503으로 거절한다.

사용자 선택에 따라 PNG·JPEG만 허용하고 파일당 최대 10 MiB다. 확장자·MIME·매직 바이트·이미지 헤더를 함께 확인한다. 전체 이미지 디코딩이나 시간표 인식은 수행하지 않는다. 경로·제어 문자가 포함되거나 255자를 넘는 표시 이름은 거절한다. 잘못된 입력은 400 VALIDATION_ERROR, roomId 조합은 400 INVALID_FIELD_COMBINATION, 크기 초과는 413 FILE_TOO_LARGE, 지원하지 않는 형식은 415 UNSUPPORTED_FILE_TYPE이다. 미인증·탈퇴 사용자는 401이다.

성공하면 201과 `{id, kind, name, mimeType, sizeBytes, state}` 여섯 필드를 반환한다. id는 문자열, state는 UPLOADED이며 크기·MIME는 서버가 확인한 값이다. 원본은 비공개 R2 버킷에 저장하고 저장 키·버킷·업로더 ID·접근 URL은 응답에 넣지 않는다. 시간표 원본 다운로드(A009)는 아래 안내를 참고한다. 인식(A012), 시간표 확정(A015), 입장(A029)은 후속 단계다.

spring/.env에 R2_ACCOUNT_ID·R2_ACCESS_KEY_ID·R2_SECRET_ACCESS_KEY·R2_BUCKET을 설정하고 버킷 공개 접근을 끈다. R2 계정 ID는 32자리 16진수이며 나머지는 해당 버킷에 객체 쓰기·삭제 권한을 가진 값으로 설정한다. 설정이 없으면 신규 업로드만 503 DEPENDENCY_UNAVAILABLE로 거절한다. 실제 R2 연결은 이 설정 후 확인해야 한다.

```bash
curl -X POST "http://localhost:8080/api/v1/files" \
  -H "Authorization: Bearer $ACCESS_TOKEN" \
  -H "Idempotency-Key: $UPLOAD_REQUEST_KEY" \
  -F 'kind=TIMETABLE' \
  -F 'file=@/path/to/timetable.png;type=image/png'
```

같은 사용자·키·내용은 24시간 같은 201 응답을 반환하며 객체를 다시 업로드하지 않는다. 파일 이름·MIME·종류·실제 바이트 수·SHA-256이 요청 식별에 포함되므로 같은 키에 다른 정상 파일을 보내면 409 IDEMPOTENCY_KEY_REUSED다. 동시 요청의 409 REQUEST_IN_PROGRESS는 첫 요청 완료 후 같은 키로 다시 요청한다. 재요청에도 현재 사용자 상태를 확인한다.

DB 트랜잭션과 멱등 잠금을 유지한 상태에서 메타데이터를 준비하고, 공통 멱등 서비스 콜백 밖에서 R2 업로드를 수행한다. 업로드 성공 뒤 DB와 저장 응답을 커밋한다. R2 실패는 503, DB 실패는 500으로 반환하고 DB·멱등 기록을 롤백한다. 시도한 객체는 해당 요청의 고유 키로 보상 삭제한다. 강제 종료나 보상 삭제 실패 시 미참조 비공개 객체가 남을 수 있으며 원격 객체 정리 작업은 후속 범위다.

AWS SDK for Java 2.60.4를 사용한다. [Cloudflare 공식 예제](https://developers.cloudflare.com/r2/examples/aws/aws-sdk-java/)에 맞춰 region=auto·path style·chunked encoding 비활성화를 적용했고, [SDK 체크섬 설정](https://docs.aws.amazon.com/sdk-for-java/latest/developer-guide/s3-checksums.html)은 WHEN_REQUIRED로 제한한다. 연결·요청 시간 제한을 두고 SDK 로그는 자격증명·내부 경로 노출을 피하려고 꺼 둔다. 실제 저장 키는 서버 UUID로 만들며 원본 파일 이름을 사용하지 않는다.

`V202612150055__a_create_files.sql`을 적용해야 한다. 공유 DB에 더 늦은 버전(예: B report 마이그레이션)이 먼저 적용됐다면 [기존 DB 중간 마이그레이션 적용 절차](../LOCAL_DATABASE.md)에 따라 `(cd spring && ./gradlew migrateDb -PallowOutOfOrder=true)`로 누락된 파일을 적용한 뒤 실행한다. 기존 이력을 수정하거나 DB를 초기화하지 않는다. `./gradlew test --tests 'com.teamplemate.file.*'`로 실제 JWT·PostgreSQL의 권한·multipart·파일 검증·멱등·동시 요청·실패 보상과 실제 Tomcat의 413 응답을 확인한다. 저장소는 테스트 구현을 쓰며 R2 어댑터는 로컬 HTTP 서버에 실제 SDK의 서명된 PUT·DELETE를 보내 검증한다. `./scripts/test-auth-integration.sh`에는 Fake 카카오 로그인→시간표 업로드→멱등 재요청 흐름이 포함된다. 실제 R2 버킷 업로드는 자동 테스트에 포함되지 않는다.

## 본인 시간표 원본 다운로드

A009 `GET /api/v1/files/{fileId}/content`의 TIMETABLE 분기다. 활성 사용자 JWT가 필요하며 업로더 본인만 읽을 수 있다. 같은 방의 방장도 타인의 시간표 원본을 읽을 수 없다. 잘못된 문자열 BIGINT ID는 400, 미인증·탈퇴 사용자는 401, 없는 파일·타인 파일·REJECTED·보존 기간 만료는 404다. 보존 기한이 NULL이면 이 만료 조건은 적용하지 않고, 기한과 같은 순간부터 거절한다. 서버 UTC 기준이며 데모 방 시각에 영향을 받지 않는다.

성공하면 application/octet-stream과 원본 바이트를 스트리밍한다. Content-Disposition은 attachment이며 UTF-8 파일명을 제공하고 Content-Length와 Cache-Control: no-store를 반환한다. R2 주소로 리다이렉트하지 않으며 내부 저장 키·버킷·서명 URL을 응답에 넣지 않는다. 허용된 프론트 Origin에서 Content-Disposition을 읽을 수 있도록 CORS expose 헤더에 추가했다.

```bash
curl "http://localhost:8080/api/v1/files/$FILE_ID/content" \
  -H "Authorization: Bearer $ACCESS_TOKEN" \
  --output timetable.png
```

FILE_ID는 A008 업로드 응답의 id다. DB 권한·상태를 확인한 뒤 R2 GET을 열며 스트림을 전송하는 동안 DB 트랜잭션을 유지하지 않는다. 객체 헤더의 크기가 메타데이터와 다르면 스트림을 닫고 503으로 거절한다. 원격 객체 누락·저장소 오류도 503이다. 전송 도중 연결이 끊기면 이미 전송한 바이트를 JSON 오류로 바꿀 수 없으므로 클라이언트는 불완전한 다운로드를 다시 요청해야 한다. 스트림 읽기·종료 오류에는 원격 내부 경로를 전달하지 않고, 완료 전 종료는 SDK 연결을 중단한다.

HEAD는 같은 본인 권한을 검사하고 본문 없이 헤더만 반환하며 R2 객체를 열지 않는다. Range 부분 전송은 이번 범위에서 지원하지 않고 전체 파일을 200으로 반환한다. UPLOADED·PROCESSING·READY 원본은 조회할 수 있다. ASSIGNMENT·RUBRIC·RECORDING·REPORT 다운로드는 각 접근 규칙이 연결되기 전까지 본인 요청도 503으로 거절한다. 기여 PDF의 전원 확인 규칙은 후속 단계에서 연결한다.

`./gradlew test --tests com.teamplemate.file.TimetableDownloadApiTest --tests com.teamplemate.file.TimetableDownloadHttpTest --tests com.teamplemate.file.port.R2ObjectStorageTest --tests com.teamplemate.file.port.ObjectReadStreamTest`로 실제 JWT·PostgreSQL의 업로드→다운로드·권한·만료·헤더·CORS와 실제 Tomcat 응답, 로컬 서버의 SDK GET·중단 스트림을 확인한다. `./scripts/test-auth-integration.sh`에는 Fake 카카오 로그인→업로드→본인 다운로드가 포함된다. 실제 R2 실연결 점검은 이번 작업 범위에서 제외하며 새 마이그레이션은 없다.

## 개인 시간표 인식 작업 상태 조회

A010 `GET /api/v1/jobs/{jobId}`는 활성 사용자가 본인이 요청한 TIMETABLE_PARSE 작업을 조회한다. JWT가 필요하며 GET에 멱등 키는 필요하지 않다. `Job`의 8개 필드를 항상 반환하고, id·resourceId는 문자열이다. 작업 상태가 FAILED여도 상태 조회 자체가 성공하면 HTTP 200이다.

```bash
curl "http://localhost:8080/api/v1/jobs/$JOB_ID" \
  -H "Authorization: Bearer $ACCESS_TOKEN"
```

응답 예시는 다음과 같다. 프런트는 인식 시작 응답의 jobId로 2초 간격으로 조회하고 SUCCEEDED·FAILED에서 폴링을 멈춘다.

```json
{"id":"123","kind":"TIMETABLE_PARSE","status":"FAILED","stage":"EXTRACT","resourceType":"TIMETABLE","resourceId":"45","errorCode":"EXTRACTION_FAILED","manualEntryAvailable":true}
```

resourceId가 없으면 resourceType도 null이다. 실패한 시간표 작업에 결과 초안 ID가 있을 때만 manualEntryAvailable=true다. QUEUED·RUNNING·SUCCEEDED는 false이며 errorCode도 null이다. 초안 생성·존재 검증과 실제 직접 입력 화면 연결은 A012·A014·A015에서 완성한다. 이 API는 결과 ID를 조회할 뿐 초안을 만들거나 수정하지 않는다.

공개 단계는 ERD에 나온 CONVERT·STT·EXTRACT·ASSIGN만 허용하고 QUEUED의 단계와 알 수 없는 단계는 null로 반환한다. FAILED의 오류 코드는 EXTRACTION_FAILED·NO_VALID_CONTENT·DEPENDENCY_UNAVAILABLE·INTERNAL_ERROR만 공개하며 null·미등록 값은 INTERNAL_ERROR로 바꾼다. 원시 AI 결과·스택·경로·요청자·방 ID·재시도 횟수·내부 시각은 응답에 넣지 않는다. GET은 DB를 변경하지 않으며 Cache-Control: no-store를 적용한다.

타인·없는 작업과 아직 권한 연결 전인 팀 작업은 같은 404 RESOURCE_NOT_FOUND다. 현재는 요청자 본인이라도 ASSIGNMENT_PARSE·PLAN·MEETING_PROCESS·REPORT_PDF를 조회할 수 없다. 팀 회의 작업은 후속 구현에서 방 멤버 권한을 연결한다. 잘못된 ID는 400 VALIDATION_ERROR, 미인증·없는 사용자·탈퇴는 401 UNAUTHENTICATED다. 오류는 공통 4필드와 X-Request-Id를 사용한다.

이번 단계에는 작업 상태를 저장할 jobs 테이블과 조회 API만 추가한다. **업로드 응답의 file id를 jobId로 사용하면 안 된다. 현재 업로드는 작업을 만들지 않으며 A012가 구현되기 전에는 정상 사용 흐름에서 조회할 작업이 생기지 않는다.** 인식 시작·실행(A012), 실패 작업 수동 재시도(A011), 시간표 조회·확정(A013~A015), 입장(A029)은 후속 단계다.

새 마이그레이션 V202612151100__a_create_jobs.sql을 적용한다. 더 늦은 버전이 이미 적용된 DB는 [기존 DB 중간 마이그레이션 적용 절차](../LOCAL_DATABASE.md)에 따라 누락된 파일을 적용한다. 기존 SQL은 수정하지 않는다. 테스트는 전용 PostgreSQL에만 작업을 만들며 개발 DB에 임의 작업을 넣지 않는다.

## 시간표 캡처 인식 시작

A012 `POST /api/v1/users/me/timetables`는 활성 사용자의 본인 TIMETABLE 원본으로 인식을 시작한다. JWT와 Idempotency-Key가 필요하다. 요청은 문자열 fileId 하나이며 숫자·null·추가 필드·중복 필드는 400 VALIDATION_ERROR다. 타인·없는 파일·만료·REJECTED·다른 종류 파일은 404 RESOURCE_NOT_FOUND로 숨긴다. 미인증·없는 사용자·탈퇴는 401 UNAUTHENTICATED다.

```bash
curl -X POST "http://localhost:8080/api/v1/users/me/timetables" \
  -H "Authorization: Bearer $ACCESS_TOKEN" \
  -H "Idempotency-Key: $PARSE_REQUEST_KEY" \
  -H 'Content-Type: application/json' \
  --data "{\"fileId\":\"$FILE_ID\"}"
```

성공하면 `202 {"jobId":"123","status":"QUEUED","pollAfterMs":2000}`를 반환한다. 같은 사용자·키·fileId는 24시간 같은 응답을 돌려주며 DRAFT·작업·실행 이벤트를 다시 만들지 않는다. 다른 fileId로 같은 키를 쓰면 409 IDEMPOTENCY_KEY_REUSED이며, 처리 중 충돌은 409 REQUEST_IN_PROGRESS 후 같은 키로 재요청한다. 저장 응답을 돌려줄 때도 현재 계정·파일 권한을 확인한다. 서로 다른 키는 새 DRAFT 버전을 만들며 사용자별 버전을 DB 트랜잭션 잠금으로 순서대로 배정한다.

DRAFT와 개인 TIMETABLE_PARSE 작업, 멱등 응답을 한 트랜잭션에 저장하고 커밋 후 비동기 worker를 호출한다. 별도의 2스레드·대기 20개 실행기를 사용한다. 같은 작업은 QUEUED에서 RUNNING으로 한 번만 전이하므로 중복 worker가 AI를 다시 호출하지 않는다. 실행기 포화는 FAILED·DEPENDENCY_UNAVAILABLE로 기록한다. 외부 R2·AI 호출 중에는 DB 트랜잭션을 유지하지 않는다.

R2에서 원본 크기를 확인하고 스트림을 닫은 뒤 AI 서버의 `POST /internal/v1/timetable-parses`에 `{mimeType,imageBase64}`를 보낸다. 파일 경로·원본 이름·사용자 ID는 AI 요청에 넣지 않는다. AI_BASE_URL과 SPRING_SERVICE_TOKEN을 기존 설정 방식으로 지정하고 AI 서버의 서비스 토큰과 맞춘다. R2 설정은 업로드 안내와 같다. 원본 이미지는 PNG·JPEG와 10 MiB 범위다. 구조화 출력의 자동 재시도 1회는 AI API에서 수행하며 Spring은 같은 HTTP 호출을 자동 반복하지 않는다.

AI 응답은 `{events:[{title,dayOfWeek,startTime,endTime,location}],modelId,promptVersion}`다. Spring도 요일 1~7, HH:mm, 시작보다 늦은 종료, 제목·장소 200자 이하와 제어 문자 금지, 같은 요일의 시간 겹침을 검증한다. 완전히 같은 수업은 한 번만 남기고 요일·시각순으로 정렬한다. 한 결과는 최대 200개 수업·256 KiB 응답까지 처리한다. 빈 수업 목록은 NO_VALID_CONTENT, 잘못된 수업은 EXTRACTION_FAILED다. 통신 장애·미등록 원격 오류·읽을 수 없는 응답은 DEPENDENCY_UNAVAILABLE로 바꾸고 원격 오류 본문을 노출하지 않는다.

정상 결과의 검증된 수업 목록만 parsed_result에 저장하고 작업을 SUCCEEDED로 바꾼다. 시간표는 DRAFT로 유지하며 기존 확정 시간표나 schedule_events를 바꾸지 않는다. 학기 적용 날짜·timezone과 최종 수업 수정·확정은 A015에서 처리한다. 실패하면 빈 DRAFT와 resourceId를 유지하고 A010에서 FAILED·공개 errorCode·manualEntryAvailable=true를 확인할 수 있다. 결과 저장 실패는 초안 변경과 성공 상태를 함께 롤백한다. 초안 조회·확정(A014·A015), 수동 재시도(A011), 서버 재시작 후 미완료 작업 복구는 이번 범위에 포함하지 않는다.

새 마이그레이션 V202612151943__a_create_timetables.sql을 적용한다. 기존 SQL은 수정하지 않는다. `./gradlew test --tests 'com.teamplemate.timetable.*'`로 권한·엄격한 입력·멱등·동시 버전 배정·롤백·worker 오류와 실제 Spring HTTP→로컬 AI HTTP→DRAFT 저장을 검증한다. 자동 검증은 전용 PostgreSQL·테스트 객체 저장소·로컬 AI 서버를 사용한다. 실제 R2·Gemini 연결은 포함하지 않는다.

## 인식 초안·시간표 버전 조회

A014 `GET /api/v1/users/me/timetables/{timetableId}`는 활성 사용자 본인의 특정 시간표 버전을 조회한다. A010의 resourceId가 timetableId이며 fileId·jobId와 구분한다. JWT가 필요하고 GET에는 Idempotency-Key가 필요하지 않다.

```bash
curl "http://localhost:8080/api/v1/users/me/timetables/$TIMETABLE_ID" \
  -H "Authorization: Bearer $ACCESS_TOKEN"
```

응답은 id·state·version·events 4개 필드다. DRAFT·CONFIRMED·ARCHIVED 모두 본인 조회가 가능하며 새 버전을 만들어도 이전 버전의 수업과 섞이지 않는다. 인식 대기·실패로 수업이 없으면 events=[]를 반환하며 조회만으로 인식을 다시 실행하지 않는다.

```json
{"id":"45","state":"DRAFT","version":1,"events":[{"id":"101","kind":"CLASS","title":"알고리즘","recurrence":"WEEKLY","dayOfWeek":1,"startTime":"09:00","endTime":"10:00","timezone":"Asia/Seoul"}]}
```

인식 수업은 schedule_events의 실제 문자열 BIGINT ID를 사용하고 반복 조회해도 같은 ID를 반환한다. 사용자 선택에 따라 인식 완료 시 DRAFT에 연결된 CLASS·WEEKLY 일정으로 저장하며 timezone 기본값은 Asia/Seoul이다. 조회할 때는 저장된 timezone을 그대로 반환한다. 장소·적용 날짜·단일 일정 시각은 저장된 값이 있을 때만 해당 필드를 반환한다. 선택 필드에 null을 넣지 않으며 원시 parsed_result·원본 파일 정보·소유자 ID·작업 정보는 공개하지 않는다.

일정·인식 초안·작업 성공 상태는 한 트랜잭션에 저장하고 실패 시 함께 롤백한다. 새 마이그레이션 V202612151944__a_create_schedule_events.sql은 기존 인식 결과의 수업도 이관하며 원래 시간표의 상태·버전·수정 시각을 바꾸지 않는다. 조회는 구조화 일정만 읽으므로 원본 이미지가 만료되어도 저장된 시간표는 조회할 수 있다. GET은 DB 쓰기·원격 저장소·AI 호출 없이 실행하며 Cache-Control: no-store를 사용한다.

타인·없는 시간표는 같은 404 RESOURCE_NOT_FOUND로 숨긴다. 방장·팀원 권한이나 요청의 userId·헤더로 우회할 수 없다. 잘못된 ID는 400 VALIDATION_ERROR, 미인증·없는 사용자·탈퇴는 401 UNAUTHENTICATED다. 오류는 공통 4필드와 X-Request-Id를 따른다.

DRAFT 일정은 확인용 초안이며 가용 시간·담당 추천·입장 조건의 확정 시간표로 사용하지 않는다. 이 단계에는 계산 연결, 현재 확정 시간표 조회(A013), 수정·확정(A015), 수업 외 일정 CRUD와 입장(A029)을 포함하지 않는다. 확정 시 학기 적용 날짜·timezone·수업 수정본을 검증하는 흐름은 A015에서 완성한다.

`./gradlew test --tests 'com.teamplemate.timetable.*'`로 인식→조회·일정 ID 안정성·상태·소유권·스푸핑·버전 격리·큰 ID·조회 무변경과 저장 실패 롤백을 검증한다. TimetableEventsMigrationTest는 기존 초안이 있는 PostgreSQL에 새 마이그레이션을 적용해 이관·재실행을 확인한다. TimetableParseHttpTest는 실제 Spring HTTP→로컬 AI HTTP→DRAFT 저장→A014 조회 흐름을 포함한다.

## 현재 확정 시간표 조회

A013 `GET /api/v1/users/me/timetables/current`는 활성 사용자 본인의 가장 최근 CONFIRMED 시간표를 반환한다. DRAFT·ARCHIVED와 다른 사용자의 시간표는 제외한다. 응답은 A014와 같은 id·state·version·events이며 저장된 수업 ID와 timezone을 유지한다. JWT가 필요하고 멱등 키는 필요하지 않다.

```bash
curl "http://localhost:8080/api/v1/users/me/timetables/current" \
  -H "Authorization: Bearer $ACCESS_TOKEN"
```

확정 시간표가 없으면 404 TIMETABLE_NOT_FOUND, 미인증·없는 사용자·탈퇴 사용자는 401 UNAUTHENTICATED다. 조회는 DB를 변경하거나 원본 파일·AI를 호출하지 않으며 Cache-Control: no-store를 사용한다. 확정 저장은 A015에서 제공한다.

`./gradlew test --tests 'com.teamplemate.timetable.CurrentTimetableApiTest'`로 실제 PostgreSQL과 JWT, HTTP 경로에서 상태·소유권·오류·조회 무변경을 검증한다. 확정 저장 API가 구현되기 전까지 테스트는 확정 시간표를 SQL로 준비한다.

## 시간표 수정·확정

A015 `PUT /api/v1/users/me/timetables/{timetableId}/confirmation`은 본인의 DRAFT 또는 현재 CONFIRMED 시간표를 확정한다. JWT와 Idempotency-Key가 필요하다. `version`은 조회한 버전이며 `events`에는 유지할 수업을 모두 보낸다. 빈 배열도 허용한다. 인식 작업이 QUEUED·RUNNING이면 409 INVALID_STATE다.

```bash
curl -X PUT "http://localhost:8080/api/v1/users/me/timetables/$TIMETABLE_ID/confirmation" \
  -H "Authorization: Bearer $ACCESS_TOKEN" -H "Idempotency-Key: $REQUEST_KEY" \
  -H 'Content-Type: application/json' \
  -d '{"version":1,"events":[{"kind":"CLASS","title":"알고리즘","recurrence":"WEEKLY","dayOfWeek":1,"startTime":"09:00","endTime":"10:00","validFrom":"2026-09-01","validUntil":"2026-12-31","timezone":"Asia/Seoul"}]}'
```

WEEKLY는 요일·시작/종료 시각·적용 시작/종료 날짜가 필요하다. ONCE는 offset이 있는 startsAt·endsAt이 필요하며 주간 필드와 함께 보낼 수 없다. 두 경우 모두 유효한 timezone을 지정하고 종료는 시작 이후여야 한다. CLASS 이외 종류·알 수 없는 필드·중복 JSON 필드는 거절한다.

성공 시 이전 CONFIRMED를 ARCHIVED로 바꾸고 수업 전체와 증가한 사용자별 버전을 함께 저장한다. DRAFT는 같은 ID로 확정한다. 현재 확정본을 수정하면 새 ID의 확정본을 만들고 이전 스냅샷을 보관한다. 같은 키와 본문은 저장된 응답을 반환하며 다른 본문은 409 IDEMPOTENCY_KEY_REUSED, 버전이 오래됐으면 409 VERSION_CONFLICT다. 타인·없는 ID는 404 RESOURCE_NOT_FOUND, 잘못된 필드·조합은 400이다.

`./gradlew test --tests 'com.teamplemate.timetable.TimetableConfirmApiTest' --tests 'com.teamplemate.timetable.TimetableParseHttpTest'`로 권한·버전·멱등·동시 요청·롤백과 인식 성공 및 실패 후 직접 입력의 실제 HTTP 흐름을 확인한다.

## 초대 링크 발급

A026 `POST /api/v1/rooms/{roomId}/invites`는 활성 방장만 호출한다. access JWT와 `Idempotency-Key`가 필수이며 요청 본문은 보내지 않는다. 성공하면 `201`과 `{id, url, expiresAt}`를 반환한다. ID는 문자열이고 만료 시각은 UTC offset이 포함된 ISO 8601이다.

`INVITE_TOKEN_SECRET`에 인증 키들과 별도로 생성한 최소 32바이트의 난수를 설정한다(`openssl rand -hex 32`). 설정이 없거나 짧거나 인증 키와 같으면 초대 발급만 `503 DEPENDENCY_UNAVAILABLE`로 거절한다. 발급된 URL은 `FRONTEND_ORIGIN/invites/{token}`이며 프론트의 초대 화면에서 처리할 경로다. 프론트 초대 화면·A029 입장은 후속 작업이다. A028 API는 아래 안내를 참고한다. QR 이미지는 프론트가 이 URL로 만든다.

링크는 서버 UTC 시각 기준 7일간 유효하고 데모 방 시각에는 영향을 받지 않는다. 새 키로 발급해도 기존 링크는 유지한다. 폐기는 아래 A027 API로 처리한다. 같은 방장·방·키의 재요청은 24시간 동안 같은 `201` 응답을 반환하며, 재요청에도 현재 방장 권한을 확인한다. 동시 요청은 `409 REQUEST_IN_PROGRESS`가 될 수 있으며 첫 요청 완료 후 같은 키로 다시 요청한다.

토큰은 전용 비밀키의 HMAC-SHA256으로 만들고 `room_invites`에는 SHA-256 해시만 저장한다. 멱등 기록에는 ID·만료 시각·URL 접두사만 저장하며 토큰·URL 원문을 저장하지 않는다. 같은 키와 저장한 만료 시각으로 토큰을 재구성하므로 `INVITE_TOKEN_SECRET`은 모든 서버에서 동일하게 유지한다. 키를 바꾸면 기존 멱등 응답 재구성이 실패할 수 있으며 이때 잘못된 링크 대신 503을 반환한다. 기존 원문 링크의 해시 기록은 변경하지 않는다.

```bash
curl -X POST "http://localhost:8080/api/v1/rooms/$ROOM_ID/invites" \
  -H "Authorization: Bearer $ACCESS_TOKEN" \
  -H "Idempotency-Key: $INVITE_REQUEST_KEY"
```

로그인과 방 생성 후 본인의 `ACCESS_TOKEN`·`ROOM_ID`와 새 `INVITE_REQUEST_KEY`로 호출한다. 같은 키로 다시 요청해 응답 세 필드가 같고 DB 행이 늘지 않는지 확인한다. 다른 키로 발급한 뒤 기존 초대의 `revoked_at`이 NULL인지 확인한다. 미인증·탈퇴 사용자는 401, 일반 멤버·LEFT·다른 방 방장·없는 방은 403이며 잘못된 방 ID·키·요청 본문은 400이다. 토큰·URL은 로그나 이슈에 붙이지 않는다.

새 Flyway 파일 `V202612142355__a_create_room_invites.sql`을 적용해야 한다. 자동 검증은 `./gradlew test --tests com.teamplemate.room.RoomInviteApiTest --tests com.teamplemate.room.service.InviteLinksTest`로 실행한다. 실제 JWT·PostgreSQL에서 권한·멱등·동시 요청·실패 롤백·7일 만료·해시 저장·DB 제약을 검증한다. `./scripts/test-auth-integration.sh`에는 Fake 카카오 로그인→방 생성→초대 발급·재요청 흐름이 포함된다.

## 초대 폐기

A027 `DELETE /api/v1/rooms/{roomId}/invites/{inviteId}`는 현재 활성 방장만 호출할 수 있다. access JWT가 필요하고 본문과 Idempotency-Key는 필요하지 않다. 성공하면 본문 없는 `204`를 반환한다. 같은 방의 초대만 처리하고 기록을 삭제하지 않으며 서버 UTC 시각으로 `revoked_at`과 `updated_at`을 남긴다.

반복·동시 폐기도 `204`이며 최초 폐기 시각을 유지한다. 만료된 초대도 폐기할 수 있고 다른 초대는 변경하지 않는다. 새 방장은 이전 방장이 발급한 초대도 폐기할 수 있다. 잘못된 ID는 400, 미인증·탈퇴 사용자는 401, 비방장·LEFT·없는 방은 403, 다른 방의 초대·없는 초대는 404다. 브라우저에서는 설정한 FRONTEND_ORIGIN에만 DELETE CORS를 허용한다.

```bash
curl -X DELETE "http://localhost:8080/api/v1/rooms/$ROOM_ID/invites/$INVITE_ID" \
  -H "Authorization: Bearer $ACCESS_TOKEN"
```

A026 발급 응답의 id를 INVITE_ID로 사용한다. 같은 발급 키로 재요청하면 기존 URL을 반환하며 폐기 상태를 되돌리지 않는다. 새 초대가 필요하면 새 발급 키를 사용한다. A028 미리보기는 폐기된 링크에 410을 반환한다. A029 입장에서 폐기된 링크를 거절하는 처리는 해당 기능 단계에서 구현한다.

`./gradlew test --tests com.teamplemate.room.RoomInviteRevocationApiTest`로 권한·방 격리·반복 및 동시 폐기·기록 보존·만료·CORS를 검증한다. `./scripts/test-auth-integration.sh`에는 Fake 카카오 로그인→방 생성→초대 발급→폐기·재요청 흐름이 포함된다. A027 자체의 새 마이그레이션은 없으며 A026의 room_invites 테이블을 사용한다.

## 초대 미리보기

A028 `GET /api/v1/invites/{token}`은 로그인 없이 호출한다. A026에서 받은 URL의 마지막 경로가 token이며 프론트 초대 화면은 이 API를 호출해 정보를 표시한다. 응답은 `200`과 `{roomName, deadlineAt, contributionNotice}` 세 필드뿐이다. 방·팀원·소유자 ID, 닉네임·토큰·해시는 반환하지 않는다. 기여 안내 문구는 “방에서의 협업 활동이 기여 기록으로 남습니다.”이다. 이 조회로 멤버십이나 동의 기록은 생기지 않는다.

서버 UTC 시각이 expires_at과 같거나 이후이면 만료이며, revoked_at이 있으면 폐기 상태다. 두 경우 모두 `410 INVITE_EXPIRED`를 반환한다. 알 수 없거나 발급 형식(43자리 URL-safe 토큰)에 맞지 않는 값은 `404 RESOURCE_NOT_FOUND`다. 데모 시각·방장의 계정 상태는 링크 자체의 유효기간을 바꾸지 않는다. 조회에는 초대 비밀키가 필요하지 않으며 저장된 토큰 해시로 확인한다.

```bash
curl "http://localhost:8080/api/v1/invites/$INVITE_TOKEN"
```

응답과 오류에는 `Cache-Control: no-store`가 적용된다. 이 GET API에서는 불필요한 Authorization 헤더를 무시하며 다른 방 API와 미리보기 경로의 POST·하위 경로는 기존 인증을 유지한다. 브라우저 요청은 설정한 FRONTEND_ORIGIN의 CORS 정책을 따른다.

앱 필터가 Spring Security·MVC보다 먼저 초대 경로를 redacted로 바꿔 로그에 전달하고, 원문은 직렬화하지 않는 요청 내부 객체로 조회 서비스에 전달한다. DEBUG/TRACE 로그도 같은 방식으로 검증한다. Tomcat access log는 비활성화되어 있으며 앞단 Nginx·프록시에서도 `/api/v1/invites/*`의 원문 경로를 마스킹하거나 해당 접근 로그를 끈다. 토큰·URL을 이슈나 공유 로그에 붙이지 않는다.

`./gradlew test --tests com.teamplemate.room.InvitePreviewApiTest --tests com.teamplemate.room.InvitePreviewHttpTest`로 공개 조회·만료 경계·폐기·필드 제한·기록 불변·CORS·로그를 검증한다. 실제 HTTP 테스트는 context path가 있는 내장 Tomcat에서 익명 200과 폐기 후 410·원문 로그 미노출을 확인한다. `./scripts/test-auth-integration.sh`에는 Fake 카카오 로그인→방 생성→발급→익명 미리보기→폐기→410 흐름이 포함된다. 새 마이그레이션은 없다. 프론트 화면·QR 표시·A029 입장은 후속 작업이다.

## 내 방 목록

A020 `GET /api/v1/rooms`는 본인의 활성 멤버 방을 커서로 조회한다. 요청·진행률·검증 방법은 [내 방 목록 안내](../ROOM_LIST.md)를 참고한다.

## 방 홈

A022 `GET /api/v1/rooms/{roomId}`는 활성 방 멤버에게 방 설정과 진행률을 반환한다. 응답·권한·검증 방법은 [방 홈 안내](../ROOM_HOME.md)를 참고한다.

## 내 방 닉네임 변경

A025 `PATCH /api/v1/rooms/{roomId}/members/me`에 access JWT와 `{"nickname":"새이름"}`을 보낸다. 본인의 방 닉네임만 변경하며 전역 프로필과 다른 방의 이름은 유지한다. 요청에는 `nickname`만 허용하고 공백뿐인 이름·제어 문자는 거절한다. 길이는 Unicode 코드 포인트 기준 2~10자이며 앞뒤 공백을 자동 제거하지 않는다.

성공하면 `200`과 `{id, nickname, role, status, skills}`를 반환한다. `id`는 문자열 방 멤버 ID이고 역량이 없으면 `skills=[]`다. 같은 이름으로 다시 요청해도 성공한다. 같은 방에서는 LEFT·탈퇴 멤버도 이름을 예약하므로 중복되면 `409 NICKNAME_TAKEN`이다. 다른 방의 같은 이름은 허용한다. 잘못된 요청은 `400 VALIDATION_ERROR`, 미인증·탈퇴 사용자는 `401 UNAUTHENTICATED`, 비멤버·LEFT 멤버·없는 방은 `403 FORBIDDEN`이다.

로그인과 방 생성 후 아래 요청으로 변경하고 A024 팀원 목록을 다시 조회해 확인한다. `ACCESS_TOKEN`과 `ROOM_ID`는 본인의 값을 사용한다.

```bash
curl -X PATCH "http://localhost:8080/api/v1/rooms/$ROOM_ID/members/me" \
  -H "Authorization: Bearer $ACCESS_TOKEN" \
  -H 'Content-Type: application/json' \
  --data '{"nickname":"새이름"}'
```

자동 검증은 `./gradlew test --tests com.teamplemate.room.RoomMemberNameApiTest`로 실행한다. 실제 JWT·PostgreSQL로 권한·입력·방 격리·중복·동시 요청과 변경 후 B 포트의 표시 이름을 검증한다. 게시 대기 규칙은 실제 이름 조회와 게시 서비스를 거쳐 새 닉네임이 문구·선택지에 있으면 거절하는지 확인한다. 이 테스트의 투표 생성 포트는 Mock이며 실제 투표 엔진은 후속 작업이다. `./scripts/test-auth-integration.sh`에는 Fake 카카오 로그인→방 생성→닉네임 변경→팀원 목록·전역 프로필 확인 흐름이 포함된다.

## 초대 입장

A029 `POST /api/v1/room-memberships`에 access JWT, `Idempotency-Key`, JSON 본문을 보낸다. 토큰은 A026 URL의 마지막 경로이며 A028로 방 정보를 확인할 수 있다. 방 닉네임은 Unicode 코드 포인트 기준 2~10자다. 일정 공유와 기여 안내 동의는 모두 `true`여야 한다.

```bash
JOIN_KEY=$(uuidgen)
curl -X POST "http://localhost:8080/api/v1/room-memberships" \\
  -H "Authorization: Bearer $ACCESS_TOKEN" \\
  -H "Idempotency-Key: $JOIN_KEY" \\
  -H 'Content-Type: application/json' \\
  --data "{\\"token\\":\\"$INVITE_TOKEN\\",\\"nickname\\":\\"팀원별명\\",\\"shareSchedule\\":true,\\"acceptContributionNotice\\":true}"
```

새 입장은 본인의 CONFIRMED 시간표가 있어야 하며 성공하면 `201 Room`을 반환한다. 시간표가 없으면 `409 TIMETABLE_REQUIRED`, 닉네임 중복은 `409 NICKNAME_TAKEN`, 알 수 없는 토큰은 `404 RESOURCE_NOT_FOUND`, 만료·폐기는 `410 INVITE_EXPIRED`다. 미인증·탈퇴 사용자는 401, 잘못된 요청은 400이다.

이미 ACTIVE인 멤버는 새 키로 요청하면 기존 방을 200으로 반환하고 닉네임·동의를 변경하지 않는다. 같은 키와 같은 본문을 24시간 안에 재요청하면 최초 응답을 반환한다. 재요청 시에도 초대와 현재 멤버 권한을 확인한다. 같은 키의 본문이 달라지면 409다. LEFT 멤버는 유효한 초대와 확정 시간표로 재입장할 수 있다. 기존 멤버 ID와 최초 입장 시각을 유지하고 닉네임·동의 시각을 갱신한다. LEFT 멤버의 닉네임도 해당 방에서 예약된다.

`./gradlew test --tests com.teamplemate.room.RoomJoinApiTest --tests com.teamplemate.room.RoomJoinHttpTest`로 권한·입력·동시 입장·폐기·재요청·롤백과 실제 HTTP 흐름을 검증한다. HTTP 테스트는 카카오 교환을 대체하고 DRAFT를 준비한 뒤 로그인·방 생성·초대 발급·미리보기·시간표 확정·입장·폐기를 실제 서버에 요청한다. 토큰이 웹 로그에 남지 않는지도 확인한다. A029용 새 마이그레이션은 없다.

## 팀원의 바쁨 정보

A030 `GET /api/v1/rooms/{roomId}/busy-slots?from=...&to=...`는 활성 방 멤버에게 해당 방의 활성 팀원이 바쁜 시간을 반환한다. `from`과 `to`는 offset이 있는 ISO 8601 시각이며 `from`은 포함, `to`는 제외한다. 조회 구간은 최대 366일이다. 결과 구간은 요청 범위에 맞춰 잘라서 반환한다.

응답은 배열이며 각 항목에는 `{memberId, startsAt, endsAt}`만 있다. `memberId`는 방 멤버 ID 문자열이고 시각은 UTC다. 과목명·일정 종류·강의실·시간표 및 원본 파일 ID는 포함하지 않는다. 확정 수업과 등록된 개인 일정만 계산하고 DRAFT·ARCHIVED 수업, LEFT·탈퇴 멤버는 제외한다. 매주 반복하는 수업은 일정의 시간대와 유효 기간을 적용한다.

실제 HTTP·PostgreSQL 검증은 `./gradlew test --tests com.teamplemate.room.BusySlotHttpTest`로 실행한다.

## 실패한 시간표 인식 작업 재시도

A011 `POST /api/v1/jobs/{jobId}/retries`는 본인의 FAILED 시간표 인식 작업을 새 작업으로 다시 시작한다. access JWT와 `Idempotency-Key`가 필요하고 본문은 보내지 않는다. 성공하면 `202`와 `{jobId, status:"QUEUED", pollAfterMs:2000}`을 반환한다. 원래 실패 기록은 유지하며 새 jobId로 상태를 조회한다.

시간표가 DRAFT이고 원본이 남아 있어야 한다. 같은 시간표에 대기·실행·성공 작업이나 저장된 수업이 있으면 `409 INVALID_STATE`로 거절한다. 타인의 작업은 404로 숨기고 미인증·탈퇴 사용자는 401로 거절한다. 같은 키의 재요청은 24시간 안에 같은 응답을 반환한다. 다른 키로 동시에 요청해도 작업은 한 건만 생성된다.

`./gradlew test --tests com.teamplemate.timetable.JobRetryHttpTest`에서 실제 HTTP와 PostgreSQL로 재시도·후속 인식·중복 방지·권한을 검증한다.

## 방 설정 변경

A023 `PATCH /api/v1/rooms/{roomId}`는 활성 방장만 호출한다. JSON에 현재 `version`을 필수로 보내고 `name`, `deadlineAt`, `complaintBatchTime` 중 바꿀 필드를 함께 보낸다. 마감은 offset을 포함한 미래 시각, 배치 시각은 방 시간대의 `HH:mm`이다. 성공하면 새 `version`을 포함한 `200 Room`을 반환한다.

현재 버전이 다르면 `409 VERSION_CONFLICT`다. 마감이 달라지면 내부 `plan_recalc_required`를 기록한다. 이 필드는 응답에 노출하지 않으며 계획·고정 마감·마일스톤은 이 요청에서 수정하지 않는다. 실제 재계산은 계획 기능에서 처리한다.

`./gradlew test --tests com.teamplemate.room.RoomSettingsHttpTest`에서 실제 HTTP·PostgreSQL로 방장 권한, 필드 검증, 버전 충돌, 동시 변경, 재계산 표시를 확인한다. 마이그레이션 `V202612151945__a_room_plan_recalculation.sql`을 적용해야 한다.
