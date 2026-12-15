# 팀 공통 로컬 DB

각자 PostgreSQL을 실행하고, **같은 Git 커밋**의 `spring/src/main/resources/db/migration/` 파일을 적용한다. DB 비밀번호와 데이터는 각자 관리한다. 같은 스키마를 만드는 절차이며, 팀원의 데이터를 복제하지는 않는다.

## 처음 준비할 때

Java 21과 실행 중인 Docker Desktop, Docker Compose v2가 필요하다. 저장소 루트에서 실행한다.

```bash
# 팀에서 합의한 브랜치 또는 태그를 받은 뒤 커밋을 비교한다.
git rev-parse HEAD
cp spring/.env.example spring/.env
```

`spring/.env`의 `DB_PASSWORD`에 로컬 비밀번호를 입력한다. 예를 들어 `openssl rand -hex 24`로 생성할 수 있다. DB만 준비할 때는 카카오 키와 JWT 키를 입력할 필요가 없다. `.env`는 셸 파일이므로 특수문자나 공백을 쓰면 값을 따옴표로 감싼다.

```bash
./scripts/db-up.sh
```

이 명령은 Compose로 PostgreSQL 17(pgvector 이미지)을 띄우고, DB가 준비되면 `./gradlew migrateDb`로 SQL을 버전순으로 적용한다. API 서버는 시작하지 않는다. Flyway 이력 테이블에 적용된 버전과 체크섬을 기록하며, 재실행 시 새 파일만 적용한다. Hibernate는 API 실행 시 `ddl-auto=validate`로 엔티티와 테이블이 맞는지 확인한다.

기본 주소는 `localhost:5432/teamplemate`, 계정은 `teamplemate`다. 포트가 사용 중이면 `.env`의 `DB_PORT`와 `DB_URL`을 함께 바꾼다.

```dotenv
DB_PORT=55433
DB_URL=jdbc:postgresql://localhost:55433/teamplemate
```

데이터는 Compose의 `postgres-data` 볼륨에 남는다. 비밀번호·계정 환경변수는 **빈 볼륨을 처음 초기화할 때** 적용되므로, 이미 만든 DB의 `.env`만 바꿔도 DB 비밀번호가 변경되지는 않는다. `docker compose down -v`는 데이터를 지우므로 일반 실행 절차에 쓰지 않는다.

## 변경사항을 받은 뒤

작업을 보존하고 팀에서 공유한 최신 커밋을 받은 다음 같은 명령을 실행한다.

```bash
./scripts/db-up.sh
```

이미 실행 중인 DB에 SQL만 적용할 수도 있다. `.env`를 읽어 두고 실행한다.

```bash
set -a
source spring/.env
set +a
(cd spring && ./gradlew migrateDb)
```

다른 DB를 사용할 때는 `DB_URL`, `DB_USERNAME`, `DB_PASSWORD`를 해당 로컬 DB에 맞춘다. `db-up.sh`는 Compose DB와 다른 URL이면 실행을 거부한다.

## 이력 확인

```bash
# 저장소 루트에서 .env를 읽은 상태로 실행
docker compose exec postgres sh -c \
  'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -c "SELECT version, description, checksum, success FROM flyway_schema_history ORDER BY version;"'
```

팀원끼리 Git 커밋과 성공한 마이그레이션 버전·체크섬을 비교한다. 새 기능의 SQL이 아직 개인 브랜치에만 있다면 다른 팀원의 DB에는 생기지 않는다. 공통 브랜치에 병합하고 동일 커밋을 받은 뒤 적용해야 한다.

현재 파일은 다음 일곱 개다.

- `V202612141500__b_task_tables.sql`: 업무·담당 제안·체크리스트
- `V202612141800__b_conversation_agentrun_tables.sql`: 대화·팔로업·에이전트 실행
- `V202612141900__a_create_auth_tables.sql`: 사용자·인증 세션·사용자 기술
- `V202612142200__b_complaint_tables.sql`: 고충·규칙 제안·검토·승인
- `V202612142300__a_create_idempotency_records.sql`: 공통 멱등 요청·성공 응답 저장
- `V202612142330__a_create_rooms.sql`: 방·멤버·방장 연결·동의 기록
- `V202612142350__a_room_list_indexes.sql`: 내 방 목록 조회 인덱스

이 목록은 전체 ERD의 완성을 뜻하지 않는다. 아직 구현하지 않은 도메인은 기능 작업에서 마이그레이션을 추가한다. `langgraph` 체크포인트 테이블은 AI 서버의 `AsyncPostgresSaver.setup()`이 별도 스키마에 관리한다. pgvector 이미지는 확장을 제공하지만, 실제 `CREATE EXTENSION vector`와 임베딩 테이블은 해당 기능 마이그레이션에서 추가해야 한다.

## 기존 인증 DB를 유지하면서 합칠 때

인증 SQL(`202612141900`)만 먼저 적용한 DB에는 그보다 이른 B SQL이 미적용 상태일 수 있다. 먼저 DB를 백업하고, 이력이 위 상황과 일치하는지 확인한 뒤 **해당 로컬 DB에 한해 한 번** 실행한다.

```bash
# DB_URL 등을 기존 로컬 DB로 지정한 상태
(cd spring && ./gradlew migrateDb -PallowOutOfOrder=true)
```

기본값은 `false`다. 공유한 SQL을 수정해 체크섬 오류를 없애거나, `repair`·`baseline`·DB 초기화로 우회하지 않는다. 이미 공유·적용한 파일은 보존하고 새 변경 파일을 추가한다. 기존 DB에 Flyway 이력 없이 테이블을 수동 생성했다면 자동 적용을 멈추고 차이를 먼저 확인한다.

## 시간표·방 설정 브랜치의 이전 버전을 적용한 DB

미병합 브랜치의 시간표(1120), 일정(1140), 방 계획 재계산(1710) SQL은 공통 이력 뒤로 옮겨 각각 1943, 1944, 1945 버전이 됐다. 이미 해당 이전 파일을 로컬 DB에 적용했다면 먼저 DB를 백업하고 Flyway 이력을 확인한다. 기존 데이터를 보존하면서 새 이력을 맞추는 방법은 팀과 확인한다. 별도 빈 로컬 DB를 준비하면 기존 DB를 지우지 않고 새 이력을 검증할 수 있다. 이력에 이전 버전이 남은 DB에서 자동으로 repair나 초기화를 실행하지 않는다.

## API와 테스트

DB 준비가 끝나면 카카오·JWT 설정을 채우고 [Spring 실행 안내](spring/README.md)에 따라 API를 실행한다. 포트를 바꾼 경우 AI의 `DATABASE_URL`도 같은 DB를 가리키도록 맞춘다.

```bash
# 기존 도메인 통합 테스트는 Testcontainers의 임시 PostgreSQL 사용
(cd spring && ./gradlew test)
# 인증 통합 테스트까지 실행. 전용 임시 DB를 만들고 종료 시 제거
(cd spring && ./scripts/test-auth-integration.sh)
```

테스트는 개발용 Compose DB와 분리한다. 인증 통합 테스트의 `TEST_DATABASE_URL`은 데이터를 비우므로 `oauth_test`라는 전용 DB만 허용한다.

## 데모 방 지정

데모 운영자는 DB 연결 환경변수 `DB_URL`, `DB_USERNAME`, `DB_PASSWORD`를 설정한 셸에서 방 ID와 상태를 명시한다. 대상 DB에 방이 있어야 한다. 공개 API로 지정할 수 없다.

```bash
cd spring
./gradlew demoRoom -PdemoRoomId=123 -PdemoEnabled=true
```

해제하려면 같은 ID에 `-PdemoEnabled=false`를 사용한다. 지정하면 가상 시각을 DB 현재 시각으로 시작한다. 반복 지정은 이동한 시각과 버전을 유지한다. 해제하면 가상 시각을 지우고 방 버전을 올린다. 해제 후 다시 지정하면 새 시각으로 시작한다.

A089를 사용하려면 서버에 `TEAMPLEMATE_DEMO_ENABLED=true`를 설정한다. 기본값은 false다. `./gradlew test --tests com.teamplemate.agentrun.DemoAdvanceApiTest`에서 PostgreSQL 지정·해제와 시간 이동을 검증한다.
