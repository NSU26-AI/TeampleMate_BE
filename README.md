# 팀플메이트 BE

팀플의 악역(독촉·반대·불만 전달·기여 정리)을 대신 맡아 주는 AI 에이전트의 백엔드 저장소입니다.

- 시연: 2026-12-17 (AI Agent 소프트웨어 경진대회)
- **기능 동결: 2026-12-14 저녁**
- 우선순위는 P0 → P1 → P2이며, P0가 끝나기 전에는 P1에 손대지 않습니다.

## 1. 아키텍처
```
모바일 PWA → Nginx(HTTPS) → Spring API (@Async 실행기, @Scheduled 트리거)
                               ├─ PostgreSQL (업무 데이터 · pgvector · LangGraph 체크포인트)
                               ├─ Cloudflare R2 (파일 원본)
                               └─ FastAPI + LangGraph (AI 서버)
                                     ├─ /internal/v1/tools/* 로 Spring 도구 API 호출
                                     └─ Gemini, CLOVA Speech, FFmpeg
```

- **무엇을 할지는 에이전트가 정하고, 계산과 규칙은 Spring 코드가 지킵니다.**
- 도메인 데이터는 Spring만 변경합니다. AI 서버는 체크포인트와 임베딩 인덱스만 직접 관리합니다.
- 긴 작업은 `@Async` + 제한된 스레드 풀 + `jobs` 테이블(202 응답 후 2초 폴링)로 처리합니다. 큐, outbox는 V2 범위입니다.
- 외부에는 Nginx만 노출하고, AI 서버와 DB는 내부 네트워크에 둡니다.

## 2. 기술 스택

| 구분 | 버전·선택 |
|---|---|
| Java / Spring Boot | Java 21 (Temurin) / Spring Boot 4.0.10 / Gradle 9.5.1 Wrapper |
| Python (AI 서버) | Python 3.12.16, FastAPI 0.165.2, Pydantic 2.14.4, LangGraph 1.2.25, google-genai 3.9.0 |
| LLM | Google `gemini-3.5-flash-lite` (임베딩: `gemini-embedding-001`) |
| DB | PostgreSQL + pgvector, Flyway |
| 파일 저장 | Cloudflare R2 (S3 호환) |

### 설계 문서와 다른 확정 사항
설계 문서는 MySQL 기준으로 쓰여 있습니다. **아래가 확정이며 문서보다 우선합니다.**

| 항목 | 문서 | 확정 |
|---|---|---|
| 업무 DB | MySQL 8.4 | PostgreSQL + pgvector |
| 회의 기억 검색 | Chroma 서버 | pgvector (같은 PostgreSQL) |
| LangGraph 체크포인트 | SQLite | PostgresSaver (같은 PostgreSQL, `langgraph` 스키마) |
| 파일 원본 | 비공개 Docker 볼륨 | Cloudflare R2 비공개 버킷 |
| Spring Boot | 3.x 초안 | 4.0.10 |
| LLM | OpenAI | Google Gemini (`gemini-3.5-flash-lite`) |

Chroma, SQLite, MySQL 관련 코드와 설정은 만들지 않습니다.

ERD의 타입은 이렇게 바꿔 읽습니다.

| ERD (MySQL) | PostgreSQL |
|---|---|
| `DATETIME(6)` | `timestamptz` |
| `JSON` | `jsonb` |
| `TINYINT` | `smallint` |
| `BIGINT PK` | `bigint generated always as identity` |
| `VARCHAR` / `CHAR` | 그대로 (상태값은 enum + `CHECK` 제약) |

## 3. 저장소 구조
### 전체
```
TeampleMate_BE/
├── spring/                # Spring API 서버 (골격 생성 전)
├── ai/                    # FastAPI + LangGraph AI 서버
├── .github/               # 이슈·PR 템플릿
├── CONTRIBUTING.md        # 협업 규칙
└── README.md
```

### Spring API 서버 (예정 구조)
```
spring/src/main/
├── java/com/teamplemate/
│   ├── <domain>/          # task, conversation, complaint, report, agentrun (A: auth, room, schedule …)
│   │   ├── controller/    # REST Controller
│   │   ├── dto/           # 요청·응답 DTO (openapi 스키마명)
│   │   ├── service/       # 유스케이스, @Transactional, 계산 정책 클래스 (순수 Java)
│   │   ├── repository/    # Spring Data JPA
│   │   ├── entity/        # JPA 엔티티 (상태 전이는 메서드로, public setter 금지)
│   │   └── port/          # 다른 도메인·외부 서비스용 인터페이스 + 구현(*Adapter)
│   └── shared/            # 공통 오류, ID·시간(Clock), 멱등, 보안
└── resources/db/migration/  # Flyway 마이그레이션
```

### AI 서버 (현재 구조)
```
ai/
├── app/
│   ├── main.py            # FastAPI 앱, /health
│   ├── config.py          # 환경변수 설정
│   ├── graphs/
│   │   ├── team_manager.py  # 팀 매니저 그래프 (도구 8회·쓰기 3회 한도)
│   │   ├── checkpoint.py    # PostgresSaver 체크포인트
│   │   └── thread.py        # thread_id 규칙
│   ├── llm/client.py      # Gemini 공통 클라이언트 (구조화 출력, 도구 선택, 재시도)
│   ├── prompts/           # 프롬프트 버전 로더
│   ├── schemas/review.py  # 검토 결과 스키마
│   └── tools/
│       ├── client.py      # Spring 도구 API 클라이언트
│       ├── idempotency.py # Idempotency-Key 생성
│       └── spec.py        # 도구 정의 자료 구조
├── tests/                 # pytest
├── .env.example           # 환경변수 예시
├── pyproject.toml
└── uv.lock
```
- 다른 도메인의 repository·entity를 직접 쓰지 않습니다. **그 도메인의 service를 부르거나 내 `port/` 인터페이스를 거칩니다.**
- 아직 없는 도메인 기능은 `port/` 인터페이스 + 테스트용 Fake로 개발하고, 상대가 완성되면 `*Adapter`가 상대 service를 호출하게 연결합니다.
- 배분 점수, 위험도 같은 계산 규칙은 별도 정책 클래스로 빼서 DB 없이 단위 테스트합니다.

### port란
**내 도메인이 바깥에 필요한 기능을 먼저 적어 두는 인터페이스**입니다. 상대 코드가 아직 없어도 개발과 테스트를 할 수 있습니다.

```java
// task/port/RoomPort.java : 필요한 기능만 적는다
public interface RoomPort {
    boolean isMember(long roomId, long memberId);
}

// 테스트 : 가짜 구현으로 지금 바로 확인한다
class FakeRoomPort implements RoomPort {
    public boolean isMember(long roomId, long memberId) { return true; }
}

// task/port/RoomPortAdapter.java : 상대(A)의 service가 생기면 연결한다
@Component
class RoomPortAdapter implements RoomPort {
    private final RoomService roomService;

    RoomPortAdapter(RoomService roomService) { this.roomService = roomService; }

    public boolean isMember(long roomId, long memberId) {
        return roomService.isMember(roomId, memberId);
    }
}
```
`TaskService`는 `RoomPort`만 알기 때문에 구현을 바꿔도 고치지 않습니다.

## 4. 도메인 분담

| 도메인 | 범위 |
|---|---|
| **A** | 인증·사용자·방, 시간표·회의, 회의록·출석, 과제·계획, 파일·작업·투표·푸시 기반 |
| **B** | 할 일·배분(`task`), 팀 대화·팔로업(`conversation`), 익명 고충·규칙 제안(`complaint`), 기여 리포트(`report`), 에이전트 실행(`agentrun`), AI 공통 |

- 다른 도메인의 Repository를 직접 쓰지 않고 **소유자의 서비스(포트)만 호출합니다.**
- 상대 도메인의 기능이 필요하면 `[SYNC]` 연동 요청 이슈를 만듭니다.
- 테이블과 API 소유권은 도메인 분담안을 따릅니다.

## 5. 설계 문서
설계 문서는 저장소에 올리지 않고 팀 공유 문서로 관리합니다.

| 문서 | 내용 |
|---|---|
| 기획서 v3 | 제품 콘셉트, 화면 (기술 부분은 초안) |
| PRD | 기능 F-01~F-20 수용 기준, 에이전트 요구사항 |
| 01 기술스택 | 기술·버전 권고 |
| 02 ERD | 테이블, 제약, 상태 전이 |
| 03 API 명세서 / `openapi.json` | 공통 계약, API A001~A108 (**필드와 타입은 openapi.json 기준**) |
| 04 도메인 분담안 | A/B 테이블·API 소유권, 연동 순서 |
| 05 기술 Tradeoff | 후보 비교, 채택 이유 |

충돌 시 우선순위: **위 확정 사항 > 기술스택·Tradeoff > ERD·API > PRD > 기획서**

## 6. 공통 API 계약 (요약)
- 외부 API는 `/api/v1`, AI 도구 API는 `/internal/v1`
- 초대 입장 A029의 동의·시간표 조건과 요청·검증 방법은 [Spring 초대 입장 안내](spring/README.md#초대-입장)를 따른다.
- 시간표 수정·확정 A015의 요청·오류·검증은 [Spring 실행 안내](spring/README.md#시간표-수정확정)를 따른다.
- 현재 확정 시간표 조회 A013의 계약·호출·검증은 [Spring 실행 안내](spring/README.md#현재-확정-시간표-조회)를 따른다.
- 인식 초안·시간표 버전 조회 A014의 응답·권한·검증은 [Spring 실행 안내](spring/README.md#인식-초안시간표-버전-조회)를 따른다.
- 시간표 캡처 인식 시작 A012의 호출·비동기 처리·구현 범위는 [Spring 실행 안내](spring/README.md#시간표-캡처-인식-시작)를 따른다.
- 개인 시간표 인식 작업 상태 A010의 계약·호출·구현 범위는 [Spring 실행 안내](spring/README.md#개인-시간표-인식-작업-상태-조회)를 따른다.
- ID는 문자열로 직렬화한 BIGINT
- 시각은 offset이 포함된 ISO 8601, DB에는 UTC 저장. 계산은 방 timezone 기준
- 성공은 리소스를 그대로 반환, 목록은 `{items, nextCursor}`
- 오류는 `{"code","message","requestId","fieldErrors"}`
- POST 생성·작업·내부 도구는 `Idempotency-Key` 필수
- 멱등 키 저장·재응답은 [공통 서비스 연동 안내](IDEMPOTENCY.md)를 따른다. 기존 API에는 호출 지점을 연결해야 적용된다.
- 내 방 목록 A020의 조회·페이지 이동·진행률은 [내 방 목록 안내](ROOM_LIST.md)를 따른다.
- 방 홈 A022의 응답·접근 권한·검증 방법은 [방 홈 안내](ROOM_HOME.md)를 따른다.
- 방 생성 A021의 요청·응답과 검증 방법은 [방 생성 안내](ROOM_CREATION.md)를 따른다.
- B 외부 API의 JWT·활성 멤버 확인은 [방 멤버 권한 안내](ROOM_ACCESS.md)를 따른다.
- 팀원 목록 A024의 반환 범위·역량·검증 방법은 [팀원 목록 안내](ROOM_MEMBERS.md)를 따른다.
- 시간표 PNG·JPEG 업로드(A008 TIMETABLE)의 설정과 검증은 [Spring 실행 안내](spring/README.md#시간표-이미지-업로드)를 따른다.
- 본인 시간표 원본 다운로드(A009 TIMETABLE)의 권한과 스트림 검증은 [Spring 실행 안내](spring/README.md#본인-시간표-원본-다운로드)를 따른다.
- `version`이 다르면 409, 타인의 비공개 자원은 404
- 엔티티를 직접 직렬화하지 않고, 고충 연결 정보·검토 원문·저장 경로는 팀 응답에 넣지 않습니다.

## 7. DB 마이그레이션
- 위치: `spring/src/main/resources/db/migration/`
- 파일명: `V<yyyyMMddHHmm>__<a|b>_<설명>.sql` (예: `V202612131030__b_create_tasks.sql`)
- 자세한 규칙은 [CONTRIBUTING.md](CONTRIBUTING.md#db-마이그레이션)를 봅니다.

## 8. 파일 저장과 비밀값
- 시간표 이미지, 과제 안내문, 회의 녹음, 리포트 PDF는 R2 비공개 버킷에 둡니다. 로컬에는 처리용 임시 파일만 둡니다.
- `storage_key`는 서버가 만들고 공개 API에 노출하지 않습니다.
- 비밀값은 환경변수로만 받습니다: `R2_ACCOUNT_ID`, `R2_ACCESS_KEY_ID`, `R2_SECRET_ACCESS_KEY`, `R2_BUCKET`, Gemini(`GEMINI_API_KEY`)·CLOVA 키
- 회의 기억 검색은 AI 서버의 `EMBEDDING_MODEL`에 `gemini-embedding-001`을 설정합니다. 비워 두면 임베딩 API는 503을 반환합니다.
- **비밀값을 코드, 로그, 커밋, 이슈에 넣지 않습니다.**

## 9. 실행 방법

Java 21과 Docker가 필요합니다. 저장소 루트에서 실행합니다.

```bash
cp spring/.env.example spring/.env  # DB_PASSWORD 입력
./scripts/db-up.sh                  # PostgreSQL 준비 및 공통 Flyway 마이그레이션 적용
```

DB만 준비할 때는 카카오 키가 필요하지 않습니다. 팀원 모두 같은 Git 커밋을 사용합니다. 포트 설정, 기존 DB 적용, 이력 확인은 [팀 공통 로컬 DB 안내](LOCAL_DATABASE.md)를 참고합니다.

API를 실행할 때는 카카오·인증 설정도 채웁니다.

```bash
set -a; source spring/.env; set +a
(cd spring && ./gradlew bootRun)
(cd ai && uv run uvicorn app.main:app --reload)
```

- 카카오 콘솔 설정과 인증 테스트는 [Spring 실행 안내](spring/README.md)를 참고합니다.
- `./gradlew test`는 Testcontainers를 사용하므로 Docker가 필요합니다.
- `.env`는 git에 올라가지 않습니다.

## 10. 협업 규칙
**모든 개발은 이슈로 범위를 잡고 시작합니다.**

이슈 → 브랜치(`<type>/<이슈번호>-<설명>-<이름>`) → 커밋(`type(scope): 요약 (#번호)`) → PR(`Closes #번호`) → 리뷰 후 병합

자세한 내용은 [CONTRIBUTING.md](CONTRIBUTING.md)를 봅니다.
